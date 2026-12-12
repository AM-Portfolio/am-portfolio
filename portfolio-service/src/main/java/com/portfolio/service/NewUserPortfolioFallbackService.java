package com.portfolio.service;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.asset.AssetModel;
import com.am.common.amcommondata.model.enums.BrokerType;
import com.am.common.amcommondata.model.enums.PortfolioKind;
import com.am.common.amcommondata.service.PortfolioService;
import com.portfolio.model.TimeInterval;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.redis.service.PortfolioSummaryRedisService;
import com.portfolio.redis.session.CashSessionClock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.stream.Collectors;

/**
 * Per-user Demo Account provisioner.
 *
 * <p>
 * The configured {@code app.demo.portfolio-id} is a read-only template.
 * Eligible users
 * get a personal {@link PortfolioKind#DEMO} clone they own, so intel/heatmap
 * ownership
 * checks succeed and edits stay isolated.
 *
 * <p>
 * Eligibility = no real broker book ({@link PortfolioKind#isRealBrokerBook}).
 * Paper and baskets never hide Demo. When a real broker appears, personal DEMO
 * is
 * soft-deleted (id remembered in Redis); when the last real broker is removed,
 * Demo is
 * restored to the same id when possible, otherwise re-cloned from the template.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class NewUserPortfolioFallbackService {

    @Value("${REDIS_KEY_PREFIX:portfolio:}")
    private String redisKeyPrefix;

    private String dismissedKey(String userId) {
        return demoKeyRoot("demo:dismissed:") + userId;
    }

    private String personalDemoKey(String userId) {
        return demoKeyRoot("demo:personal:") + userId;
    }

    private String demoKeyRoot(String suffix) {
        String p = (redisKeyPrefix == null || redisKeyPrefix.isBlank()) ? "portfolio:" : redisKeyPrefix;
        return p + suffix;
    }

    private static final String DEMO_DISPLAY_NAME = "Demo Portfolio";

    private final PortfolioService portfolioService;
    @org.springframework.lang.Nullable
    private final StringRedisTemplate redisTemplate;
    private final ObjectProvider<PortfolioSummaryRedisService> portfolioSummaryRedis;
    private final ObjectProvider<CashSessionClock> cashSessionClock;

    @Value("${app.demo.portfolio-id:}")
    private String demoPortfolioId;

    @Value("${spring.data.redis.portfolio-summary.cash-hours-ttl:90}")
    private int summaryCashHoursTtlSeconds = 90;

    /**
     * Resolved owner/portfolio IDs for dashboard reads.
     * Personal DEMO keeps {@code userId} as owner (no shared-template remap).
     */
    public record DemoResolution(String userId, String portfolioId) {
    }

    /**
     * Lightweight list row for {@code GET /list} (keeps API DTO mapping out of the
     * controller).
     */
    public record BasicPortfolioRow(
            String portfolioId,
            String portfolioName,
            String kind,
            Integer gapMissingCount,
            boolean dummy,
            String brokerType,
            Integer assetCount,
            Double totalValue,
            boolean hasHoldings,
            String familyMemberId,
            String familyMemberName) {
    }

    public DemoResolution resolveRequest(String userId, String portfolioId) {
        if (!isConfigured() || userId == null || userId.isBlank()) {
            return new DemoResolution(userId, portfolioId);
        }

        PortfolioModelV1 personal = ensurePersonalDemoLifecycle(userId);
        if (personal == null || personal.getId() == null) {
            return new DemoResolution(userId, portfolioId);
        }

        String personalId = personal.getId().toString();
        if (portfolioId == null
                || portfolioId.isBlank()
                || portfolioId.equals(personalId)
                || portfolioId.equals(demoPortfolioId)) {
            return new DemoResolution(userId, personalId);
        }
        return new DemoResolution(userId, portfolioId);
    }

    private static final long LIST_L1_TTL_MS = 30_000L;

    private record ListCacheEntry(List<BasicPortfolioRow> rows, long expiresAtMs) {
    }

    private record DemoLifecycleEntry(PortfolioModelV1 demo, long expiresAtMs) {
    }

    private final java.util.concurrent.ConcurrentHashMap<String, ListCacheEntry> listL1Cache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, DemoLifecycleEntry> demoL1Cache = new java.util.concurrent.ConcurrentHashMap<>();

    public void evictListCache(String userId) {
        if (userId != null && !userId.isBlank()) {
            listL1Cache.remove(userId);
            demoL1Cache.remove(userId);
        }
    }

    public List<BasicPortfolioRow> listBasicPortfolios(String userId) {
        if (userId != null) {
            ListCacheEntry cached = listL1Cache.get(userId);
            if (cached != null && cached.expiresAtMs() > System.currentTimeMillis()) {
                return cached.rows();
            }
        }
        ensurePersonalDemoLifecycle(userId);
        List<PortfolioModelV1> portfolios = portfolioService.getPortfoliosByUserId(userId);
        if (portfolios == null) {
            portfolios = Collections.emptyList();
        }

        // Batch fetch sticky NAVs in one Redis MGET instead of 2*N sequential GETs.
        Map<String, PortfolioSummaryV1> stickyMap = new java.util.HashMap<>();
        PortfolioSummaryRedisService redis = portfolioSummaryRedis.getIfAvailable();
        if (redis != null && userId != null && !userId.isBlank()) {
            List<String> ids = portfolios.stream()
                    .filter(p -> p != null && p.getId() != null)
                    .map(p -> p.getId().toString())
                    .distinct()
                    .toList();
            if (!ids.isEmpty()) {
                stickyMap.putAll(redis.getLatestSummariesBatch(userId, TimeInterval.OVERALL, ids));
                List<String> missing = ids.stream().filter(id -> !stickyMap.containsKey(id)).toList();
                if (!missing.isEmpty()) {
                    stickyMap.putAll(redis.getLatestSummariesBatch(userId, TimeInterval.ONE_DAY, missing));
                }
            }
        }
        boolean cashOpen = !stickyMap.isEmpty() && isCashOpen();

        boolean hideCdsl = hasRealBrokerBook(portfolios);
        List<BasicPortfolioRow> rows = portfolios.stream()
                .filter(portfolio -> portfolio != null)
                .filter(portfolio -> !hideCdsl || !isCdslListRow(portfolio))
                .map(p -> toBasicRow(p, stickyMap, cashOpen))
                .collect(Collectors.toList());
        if (userId != null && !rows.isEmpty()) {
            listL1Cache.put(userId, new ListCacheEntry(rows, System.currentTimeMillis() + LIST_L1_TTL_MS));
        }
        return rows;
    }

    private BasicPortfolioRow toBasicRow(
            PortfolioModelV1 portfolio, Map<String, PortfolioSummaryV1> stickyMap, boolean cashOpen) {
        boolean demo = PortfolioKind.isDemo(portfolio.getPortfolioKind());
        String kind = portfolio.getPortfolioKind() != null
                ? portfolio.getPortfolioKind().name()
                : (portfolio.getSourcePortfolioId() != null && !portfolio.getSourcePortfolioId().isBlank()
                        ? "BASKET"
                        : "BROKER");
        String broker = portfolio.getBrokerType() != null ? portfolio.getBrokerType().name() : null;
        Integer assets = portfolio.getAssetCount();
        if (assets == null) {
            assets = countAssets(portfolio);
        }
        double lines = sumCurrent(portfolio);
        // Avoid ternary unboxing NPE when document totalValue is null.
        Double totalValue = lines > 0 ? Double.valueOf(lines) : portfolio.getTotalValue();
        // Prefer sticky summary NAV when warm so list matches Dashboard/Portfolio
        // summary.
        if (portfolio.getId() != null && stickyMap != null) {
            PortfolioSummaryV1 s = stickyMap.get(portfolio.getId().toString());
            if (s != null && s.getCurrentValue() != null && s.getCurrentValue() > 0
                    && (!cashOpen || isLiveSummaryFresh(s))) {
                totalValue = s.getCurrentValue();
            }
        }
        boolean hasHoldings = demo
                || (assets != null && assets > 0)
                || (totalValue != null && totalValue > 0);
        String displayName = demo
                ? DEMO_DISPLAY_NAME
                : cdslDisplayName(portfolio, broker);
        return new BasicPortfolioRow(
                portfolio.getId() != null ? portfolio.getId().toString() : null,
                displayName,
                kind,
                portfolio.getGapMissingCount(),
                demo,
                broker,
                assets,
                totalValue,
                hasHoldings,
                portfolio.getFamilyMemberId(),
                portfolio.getFamilyMemberName());
    }

    private static double sumCurrent(PortfolioModelV1 p) {
        return assetStream(p)
                .map(AssetModel::getCurrentValue)
                .filter(v -> v != null && v > 0)
                .mapToDouble(Double::doubleValue)
                .sum();
    }

    private Double stickySummaryNav(PortfolioModelV1 portfolio) {
        if (portfolio == null || portfolio.getId() == null) {
            return null;
        }
        PortfolioSummaryRedisService redis = portfolioSummaryRedis.getIfAvailable();
        if (redis == null) {
            return null;
        }
        String owner = portfolio.getOwner();
        if (owner == null || owner.isBlank()) {
            return null;
        }
        String bookId = portfolio.getId().toString();
        try {
            // UI default interval is OVERALL ("all"); also try 1D.
            Optional<PortfolioSummaryV1> cached = redis.getLatestSummary(owner, TimeInterval.OVERALL, bookId);
            if (cached.isEmpty()) {
                cached = redis.getLatestSummary(owner, TimeInterval.ONE_DAY, bookId);
            }
            if (cached.isEmpty() || cached.get().getCurrentValue() == null) {
                return null;
            }
            PortfolioSummaryV1 summary = cached.get();
            if (isCashOpen() && !isLiveSummaryFresh(summary)) {
                // Cash open: never overlay document/AS_OF NAV onto the list.
                return null;
            }
            double nav = summary.getCurrentValue();
            return nav > 0 ? nav : null;
        } catch (Exception e) {
            log.debug("List sticky summary overlay skipped: {}", e.getMessage());
            return null;
        }
    }

    private boolean isCashOpen() {
        CashSessionClock clock = cashSessionClock.getIfAvailable();
        if (clock == null) {
            return true;
        }
        try {
            return clock.isCashOpen();
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isLiveSummaryFresh(PortfolioSummaryV1 summary) {
        if (summary == null || summary.getLastUpdated() == null) {
            return false;
        }
        if (summary.getCurrentValue() == null || summary.getCurrentValue() <= 0) {
            return false;
        }
        int ttl = Math.max(summaryCashHoursTtlSeconds, 300);
        long age = ageSeconds(summary.getLastUpdated());
        return age >= 0 && age <= ttl;
    }

    private static long ageSeconds(LocalDateTime lastUpdated) {
        Instant now = Instant.now();
        long ageIst = Duration.between(lastUpdated.atZone(ZoneId.of("Asia/Kolkata")).toInstant(), now).getSeconds();
        if (ageIst >= 0 && ageIst < Duration.ofDays(2).getSeconds()) {
            return ageIst;
        }
        return Duration.between(lastUpdated.toInstant(ZoneOffset.UTC), now).getSeconds();
    }

    private static Stream<AssetModel> assetStream(PortfolioModelV1 p) {
        if (p == null) {
            return Stream.empty();
        }
        return Stream.of(
                p.getEquityModels(),
                p.getMutualFunds(),
                p.getBonds(),
                p.getCommodities(),
                p.getCash(),
                p.getNpsModels())
                .filter(list -> list != null)
                .flatMap(list -> list.stream().map(asset -> (AssetModel) asset))
                .filter(asset -> asset != null);
    }

    private static String cdslDisplayName(PortfolioModelV1 portfolio, String broker) {
        if (isCdslListRow(portfolio)) {
            String name = portfolio.getName() == null ? "" : portfolio.getName().trim();
            if (name.isEmpty() || name.equalsIgnoreCase("CDSL") || name.equalsIgnoreCase("CAS")) {
                return "CDSL CAS";
            }
            return name;
        }
        if (portfolio.getName() != null && !portfolio.getName().isBlank()) {
            return portfolio.getName();
        }
        return broker;
    }

    static boolean isCdslListRow(PortfolioModelV1 portfolio) {
        if (portfolio.getBrokerType() == BrokerType.CAS_DEMAT) {
            return false;
        }
        if (portfolio.getBrokerType() == BrokerType.CDSL) {
            return true;
        }
        String name = portfolio.getName() == null ? "" : portfolio.getName().trim().toLowerCase();
        // Exact aggregator labels only — do not match "Mutual Funds" or short DP names.
        return name.equals("cdsl")
                || name.equals("cas")
                || name.equals("cdsl cas")
                || name.equals("cas aggregator")
                || name.contains("cdsl");
    }

    private static int countAssets(PortfolioModelV1 p) {
        int n = 0;
        if (p.getEquityModels() != null) {
            n += p.getEquityModels().size();
        }
        if (p.getMutualFunds() != null) {
            n += p.getMutualFunds().size();
        }
        if (p.getBonds() != null) {
            n += p.getBonds().size();
        }
        if (p.getCommodities() != null) {
            n += p.getCommodities().size();
        }
        if (p.getCash() != null) {
            n += p.getCash().size();
        }
        if (p.getNpsModels() != null) {
            n += p.getNpsModels().size();
        }
        return n;
    }

    /**
     * Returns the user's personal DEMO when eligible (creates on first need).
     * {@code realPortfolios} is ignored for eligibility; kept for call-site
     * compatibility.
     */
    public PortfolioModelV1 getDemoPortfolioForNewUser(String userId, List<?> realPortfolios) {
        return ensurePersonalDemoLifecycle(userId);
    }

    /**
     * Returns the personal DEMO model when {@code portfolioId} addresses it (or the
     * legacy
     * shared template id) and the user is still eligible.
     */
    public PortfolioModelV1 getDemoModelIfEligible(String userId, String portfolioId, List<?> realPortfolios) {
        PortfolioModelV1 personal = ensurePersonalDemoLifecycle(userId);
        if (personal == null || personal.getId() == null || portfolioId == null) {
            return null;
        }
        String personalId = personal.getId().toString();
        if (portfolioId.equals(personalId) || portfolioId.equals(demoPortfolioId)) {
            return personal;
        }
        return null;
    }

    /**
     * Legacy no-op restore: clears any old per-user dismiss flag.
     * Demo visibility is driven by real-broker eligibility only.
     */
    public void dismissForUser(String userId) {
        demoL1Cache.remove(userId);
        listL1Cache.remove(userId);
        if (redisTemplate == null) {
            return;
        }
        String key = dismissedKey(userId);
        try {
            Boolean removed = redisTemplate.delete(key);
            log.info("[DemoPortfolio] Cleared legacy dismiss flag for user {} (removed={})", userId, removed);
        } catch (Throwable e) {
            log.warn("[DemoPortfolio] Failed to clear dismiss flag for {}: {}", userId, e.getMessage());
        }
    }

    /**
     * Returns the configured demo template portfolio ID, or blank if not
     * configured.
     */
    public String getDemoPortfolioId() {
        return demoPortfolioId;
    }

    /** Owner of the shared template (ops / seed account), not the end user. */
    public String getDemoOwner() {
        PortfolioModelV1 demo = fetchTemplate();
        return demo != null ? demo.getOwner() : null;
    }

    /**
     * Soft-hide personal DEMO when a real broker book exists; otherwise
     * find-or-create.
     * 
     * @return active personal DEMO, or null when ineligible / unconfigured /
     *         template missing
     */
    public PortfolioModelV1 ensurePersonalDemoLifecycle(String userId) {
        if (!isConfigured() || userId == null || userId.isBlank()) {
            return null;
        }

        DemoLifecycleEntry cachedLifecycle = demoL1Cache.get(userId);
        if (cachedLifecycle != null && cachedLifecycle.expiresAtMs() > System.currentTimeMillis()) {
            return cachedLifecycle.demo();
        }

        List<PortfolioModelV1> owned = portfolioService.getPortfoliosByUserId(userId);
        if (owned == null) {
            owned = Collections.emptyList();
        }

        // Closed trade history belongs to Trade Analysis. Only a broker book
        // with current holdings replaces Demo on Dashboard and Portfolio.
        if (hasRealBrokerBook(owned)) {
            softHidePersonalDemos(userId, owned);
            demoL1Cache.put(userId, new DemoLifecycleEntry(null, System.currentTimeMillis() + LIST_L1_TTL_MS));
            return null;
        }

        List<PortfolioModelV1> existingDemos = owned.stream()
                .filter(p -> PortfolioKind.isDemo(p.getPortfolioKind()))
                .sorted(NewUserPortfolioFallbackService::compareDemoNewestFirst)
                .collect(Collectors.toList());
        if (!existingDemos.isEmpty()) {
            // Unique index may lag on first deploys / races — keep newest DEMO, soft-hide
            // extras.
            PortfolioModelV1 survivor = existingDemos.get(0);
            if (existingDemos.size() > 1) {
                softHideExtraDemos(userId, existingDemos);
            }
            rememberPersonalDemoId(userId, survivor.getId().toString());
            PortfolioModelV1 decorated = decorateDemo(survivor);
            demoL1Cache.put(userId, new DemoLifecycleEntry(decorated, System.currentTimeMillis() + LIST_L1_TTL_MS));
            return decorated;
        }

        PortfolioModelV1 restored = tryRestorePersonalDemo(userId);
        if (restored != null) {
            PortfolioModelV1 decorated = decorateDemo(restored);
            demoL1Cache.put(userId, new DemoLifecycleEntry(decorated, System.currentTimeMillis() + LIST_L1_TTL_MS));
            return decorated;
        }

        PortfolioModelV1 cloned = clonePersonalDemo(userId);
        if (cloned != null) {
            demoL1Cache.put(userId, new DemoLifecycleEntry(cloned, System.currentTimeMillis() + LIST_L1_TTL_MS));
        }
        return cloned;
    }

    /** Newest updatedAt, then createdAt, then id — deterministic survivor. */
    static int compareDemoNewestFirst(PortfolioModelV1 a, PortfolioModelV1 b) {
        java.time.LocalDateTime aUp = a != null ? a.getUpdatedAt() : null;
        java.time.LocalDateTime bUp = b != null ? b.getUpdatedAt() : null;
        int byUpdated = java.util.Comparator.nullsLast(java.time.LocalDateTime::compareTo)
                .compare(bUp, aUp);
        if (byUpdated != 0) {
            return byUpdated;
        }
        java.time.LocalDateTime aCr = a != null ? a.getCreatedAt() : null;
        java.time.LocalDateTime bCr = b != null ? b.getCreatedAt() : null;
        int byCreated = java.util.Comparator.nullsLast(java.time.LocalDateTime::compareTo)
                .compare(bCr, aCr);
        if (byCreated != 0) {
            return byCreated;
        }
        String aId = a != null && a.getId() != null ? a.getId().toString() : "";
        String bId = b != null && b.getId() != null ? b.getId().toString() : "";
        return bId.compareTo(aId);
    }

    private void softHideExtraDemos(String userId, List<PortfolioModelV1> demosNewestFirst) {
        for (int i = 1; i < demosNewestFirst.size(); i++) {
            PortfolioModelV1 extra = demosNewestFirst.get(i);
            if (extra == null || extra.getId() == null) {
                continue;
            }
            try {
                portfolioService.softDeletePortfolio(extra.getId().toString(), userId);
                log.info("[DemoPortfolio] Soft-hid duplicate DEMO {} for user {} (kept newest)",
                        extra.getId(), userId);
            } catch (Exception e) {
                log.warn("[DemoPortfolio] Failed to soft-hide duplicate DEMO {} for {}: {}",
                        extra.getId(), userId, e.getMessage());
            }
        }
    }

    static boolean hasRealBrokerBook(List<PortfolioModelV1> portfolios) {
        if (portfolios == null) {
            return false;
        }
        for (PortfolioModelV1 p : portfolios) {
            if (p == null) {
                continue;
            }
            if (PortfolioKind.isRealBrokerBook(p.getPortfolioKind(), p.getBrokerType())
                    && hasCurrentHoldings(p)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCurrentHoldings(PortfolioModelV1 portfolio) {
        return hasPositiveQuantity(portfolio.getEquityModels())
                || hasPositiveQuantity(portfolio.getMutualFunds())
                || hasPositiveQuantity(portfolio.getBonds())
                || hasPositiveQuantity(portfolio.getCommodities())
                || hasPositiveQuantity(portfolio.getCash())
                || hasPositiveQuantity(portfolio.getNpsModels());
    }

    private static boolean hasPositiveQuantity(
            List<? extends com.am.common.amcommondata.model.asset.AssetModel> assets) {
        return assets != null && assets.stream().anyMatch(asset -> asset != null
                && asset.getQuantity() != null && asset.getQuantity() > 0);
    }

    private void softHidePersonalDemos(String userId, List<PortfolioModelV1> owned) {
        for (PortfolioModelV1 p : owned) {
            if (p == null || p.getId() == null || !PortfolioKind.isDemo(p.getPortfolioKind())) {
                continue;
            }
            try {
                rememberPersonalDemoId(userId, p.getId().toString());
                portfolioService.softDeletePortfolio(p.getId().toString(), userId);
                log.info("[DemoPortfolio] Soft-hid DEMO {} for user {} (real broker present)",
                        p.getId(), userId);
            } catch (Exception e) {
                log.warn("[DemoPortfolio] Failed to soft-hide DEMO {} for {}: {}",
                        p.getId(), userId, e.getMessage());
            }
        }
    }

    private PortfolioModelV1 tryRestorePersonalDemo(String userId) {
        String remembered = recalledPersonalDemoId(userId);
        if (remembered == null || remembered.isBlank()) {
            return null;
        }
        try {
            UUID id = UUID.fromString(remembered.trim());
            PortfolioModelV1 existing = portfolioService.getPortfolioById(id);
            if (existing == null || existing.getOwner() == null || !userId.equals(existing.getOwner())) {
                forgetPersonalDemoId(userId);
                return null;
            }
            if (PortfolioKind.isDemo(existing.getPortfolioKind())) {
                rememberPersonalDemoId(userId, existing.getId().toString());
                return existing;
            }
            // Soft-deleted personal DEMO only — never rewrite BROKER/BASKET/PAPER from a
            // stale Redis id.
            if (!PortfolioKind.isDeleted(existing.getPortfolioKind())) {
                log.warn("[DemoPortfolio] Ignoring stale personal DEMO key for {} id={} kind={}",
                        userId, existing.getId(), existing.getPortfolioKind());
                forgetPersonalDemoId(userId);
                return null;
            }
            PortfolioModelV1 template = fetchTemplate();
            PortfolioModelV1 restored = portfolioService.restoreSoftDeletedAsDemo(remembered.trim(), userId, template);
            if (restored != null && restored.getId() != null) {
                rememberPersonalDemoId(userId, restored.getId().toString());
                log.info("[DemoPortfolio] Restored personal DEMO id={} for user={}", restored.getId(), userId);
                return restored;
            }
            forgetPersonalDemoId(userId);
            return null;
        } catch (IllegalArgumentException badId) {
            log.warn("[DemoPortfolio] Invalid remembered DEMO id for {}: {}", userId, remembered);
            forgetPersonalDemoId(userId);
            return null;
        } catch (Exception e) {
            log.warn("[DemoPortfolio] Failed to restore personal DEMO for {}: {}", userId, e.getMessage());
            return null;
        }
    }

    private void rememberPersonalDemoId(String userId, String portfolioId) {
        if (redisTemplate == null || userId == null || userId.isBlank() || portfolioId == null
                || portfolioId.isBlank()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(personalDemoKey(userId), portfolioId);
        } catch (Throwable e) {
            log.warn("[DemoPortfolio] Failed to remember personal DEMO id for {}: {}", userId, e.getMessage());
        }
    }

    private void forgetPersonalDemoId(String userId) {
        if (redisTemplate == null || userId == null || userId.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(personalDemoKey(userId));
        } catch (Throwable e) {
            log.warn("[DemoPortfolio] Failed to clear personal DEMO id for {}: {}", userId, e.getMessage());
        }
    }

    private String recalledPersonalDemoId(String userId) {
        if (redisTemplate == null || userId == null || userId.isBlank()) {
            return null;
        }
        try {
            return redisTemplate.opsForValue().get(personalDemoKey(userId));
        } catch (Throwable e) {
            log.warn("[DemoPortfolio] Failed to recall personal DEMO id for {}: {}", userId, e.getMessage());
            return null;
        }
    }

    private PortfolioModelV1 clonePersonalDemo(String userId) {
        PortfolioModelV1 template = fetchTemplate();
        if (template == null) {
            return null;
        }

        PortfolioModelV1 clone = PortfolioModelV1.builder()
                .id(UUID.randomUUID())
                .name(DEMO_DISPLAY_NAME)
                .description(template.getDescription())
                .owner(userId)
                .currency(template.getCurrency())
                .fundType(template.getFundType())
                .status(template.getStatus())
                .equityModels(template.getEquityModels())
                .mutualFunds(template.getMutualFunds())
                .bonds(template.getBonds())
                .commodities(template.getCommodities())
                .cash(template.getCash())
                .totalValue(template.getTotalValue())
                .investmentAmount(template.getInvestmentAmount())
                .brokerType(null)
                .portfolioKind(PortfolioKind.DEMO)
                .assetCount(template.getAssetCount())
                .createdBy(userId)
                .build();

        try {
            PortfolioModelV1 saved = portfolioService.createPortfolio(clone);
            if (saved != null && saved.getId() != null) {
                rememberPersonalDemoId(userId, saved.getId().toString());
            }
            log.info("[DemoPortfolio] Cloned personal DEMO id={} for user={} from template={}",
                    saved != null && saved.getId() != null ? saved.getId() : null,
                    userId,
                    demoPortfolioId);
            return decorateDemo(saved);
        } catch (DuplicateKeyException dup) {
            List<PortfolioModelV1> raced = portfolioService.findByOwnerAndPortfolioKind(userId, PortfolioKind.DEMO);
            if (!raced.isEmpty()) {
                PortfolioModelV1 survivor = raced.get(0);
                if (survivor.getId() != null) {
                    rememberPersonalDemoId(userId, survivor.getId().toString());
                }
                return decorateDemo(survivor);
            }
            log.warn("[DemoPortfolio] DuplicateKey cloning DEMO for {} but none found on re-read", userId);
            return null;
        } catch (Exception e) {
            log.warn("[DemoPortfolio] Failed to clone DEMO for {}: {}", userId, e.getMessage());
            return null;
        }
    }

    private PortfolioModelV1 decorateDemo(PortfolioModelV1 demo) {
        if (demo == null) {
            return null;
        }
        demo.setName(DEMO_DISPLAY_NAME);
        demo.setPortfolioKind(PortfolioKind.DEMO);
        return demo;
    }

    private boolean isConfigured() {
        return demoPortfolioId != null && !demoPortfolioId.isBlank();
    }

    private PortfolioModelV1 fetchTemplate() {
        try {
            return portfolioService.getPortfolioById(UUID.fromString(demoPortfolioId));
        } catch (Exception e) {
            log.warn("[DemoPortfolio] Could not fetch demo template id={}: {}", demoPortfolioId, e.getMessage());
            return null;
        }
    }
}
