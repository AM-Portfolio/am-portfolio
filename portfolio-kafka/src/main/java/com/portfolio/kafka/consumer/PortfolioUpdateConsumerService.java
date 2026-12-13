package com.portfolio.kafka.consumer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;

import com.portfolio.model.events.CasDocumentEvent;
import com.portfolio.model.events.NpsDocumentEvent;
import com.portfolio.model.events.PortfolioUpdateEvent;
import com.portfolio.model.history.HistoryJobMode;
import com.portfolio.model.mapper.PortfolioMapperv1;
import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.enums.PortfolioKind;
import com.am.common.amcommondata.service.PortfolioService;
import com.am.common.amcommondata.service.PortfolioSnapshotService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.kafka.publisher.PortfolioEventPublisher;
import org.springframework.context.annotation.Lazy;
import com.portfolio.redis.service.PortfolioHoldingsRedisService;
import com.portfolio.redis.service.PortfolioImportProgressRedisService;
import com.portfolio.service.accounts.AccountsHubService;
import com.portfolio.service.NewUserPortfolioFallbackService;
import com.portfolio.service.cas.CasImportService;
import com.portfolio.service.family.FamilyMemberService;
import com.portfolio.service.nps.NpsImportService;
import com.portfolio.service.intraday.IntradayCandleWarmService;
import com.portfolio.service.portfolio.BrokerPortfolioDeleteService;
import com.am.common.amcommondata.model.family.FamilyMember;
import com.portfolio.service.portfolio.PortfolioHoldingsService;
import com.portfolio.service.portfolio.PortfolioOverviewService;
import com.portfolio.service.portfolio.PortfolioIntradayService;
import com.portfolio.service.portfolio.PortfolioSummaryWarmService;
import com.portfolio.service.resolver.PortfolioEquitySymbolNormalizer;
import com.portfolio.service.scheduler.PortfolioHistoryJobService;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Consumes messages from the am-portfolio Kafka topic.
 *
 * <p>
 * Messages can originate from two sources:
 * <ul>
 * <li><b>Document Parser</b> — serialised as {@link PortfolioUpdateEvent}
 * (contains a {@code portfolioId} field)</li>
 * <li><b>Trade Management</b> — serialised as
 * {@link com.portfolio.model.events.trade.TradePortfolioSyncEvent}
 * (no {@code portfolioId} field; the portfolio is identified via the top-level
 * {@code id} field)</li>
 * </ul>
 *
 * <h3>Idempotency / de-duplication</h3>
 * <p>
 * Kafka provides <em>at-least-once</em> delivery guarantees. This means the
 * same message can be
 * delivered more than once (e.g. after a consumer restart before the offset was
 * committed, or after a
 * network blip). Without protection this would cause duplicate equity holdings
 * in MongoDB.
 *
 * <p>
 * To guard against this, every consumed message is fingerprinted with a Redis
 * key that encodes
 * the source, the portfolio-id and the Kafka offset. The key is set
 * <b>after</b> successful
 * processing with a TTL of {@value #DEDUP_TTL_HOURS} hours. A second delivery
 * of the same message
 * hits the Redis key, is recognised as a duplicate and is
 * acknowledged-and-skipped without touching
 * MongoDB.
 */
@Slf4j
@Service
@Lazy(false)
@ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = false)
@RequiredArgsConstructor
public class PortfolioUpdateConsumerService {

    // ── De-duplication constants ─────────────────────────────────────────────
    @Value("${REDIS_KEY_PREFIX:portfolio:}")
    private String redisKeyPrefix;

    private String dedupKeyPrefix() {
        String p = (redisKeyPrefix == null || redisKeyPrefix.isBlank()) ? "portfolio:" : redisKeyPrefix;
        return p + "kafka:dedup:portfolio-update:";
    }

    private static final int DEDUP_TTL_HOURS = 24;

    // ── Dependencies ─────────────────────────────────────────────────────────
    private final ObjectMapper objectMapper;
    private final PortfolioMapperv1 portfolioMapper;
    private final PortfolioService portfolioService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private NewUserPortfolioFallbackService newUserPortfolioFallbackService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PortfolioOverviewService portfolioOverviewService;
    private final PortfolioEventPublisher portfolioEventPublisher;
    private final BrokerPortfolioDeleteService brokerPortfolioDeleteService;
    @org.springframework.lang.Nullable
    private final PortfolioHoldingsRedisService portfolioHoldingsRedisService;
    @org.springframework.lang.Nullable
    private final PortfolioImportProgressRedisService portfolioImportProgressRedisService;
    @org.springframework.lang.Nullable
    private final com.portfolio.redis.service.PortfolioSummaryRedisService portfolioSummaryRedisService;
    @org.springframework.lang.Nullable
    private final com.portfolio.redis.service.PortfolioHeatmapRedisService portfolioHeatmapRedisService;
    @org.springframework.lang.Nullable
    private final com.portfolio.redis.service.ActiveMarketSymbolPublisher activeMarketSymbolPublisher;
    @org.springframework.lang.Nullable
    private final com.portfolio.redis.service.PortfolioIntelligenceRedisService portfolioIntelligenceRedisService;
    private final PortfolioEquitySymbolNormalizer portfolioEquitySymbolNormalizer;
    @org.springframework.lang.Nullable
    private final StringRedisTemplate stringRedisTemplate;
    private final PortfolioHistoryJobService portfolioHistoryJobService;
    private final PortfolioIntradayService portfolioIntradayService;
    private final IntradayCandleWarmService intradayCandleWarmService;
    private final PortfolioSnapshotService portfolioSnapshotService;
    private final CasImportService casImportService;
    private final NpsImportService npsImportService;
    private final FamilyMemberService familyMemberService;
    private final PortfolioHoldingsService portfolioHoldingsService;
    private final ObjectProvider<PortfolioSummaryWarmService> summaryWarmService;

    @Value("${app.kafka.portfolio.consumer.id:am-portfolio-consumer-group}")
    private String consumerGroupId;

    // ── Kafka listener ───────────────────────────────────────────────────────

    @jakarta.annotation.PostConstruct
    public void init() {
        objectMapper.registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule());
        objectMapper.configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @KafkaListener(topics = "${app.kafka.portfolio.topic:${app.kafka.portfolio.consumer.topic:am-portfolio}}", groupId = "${app.kafka.portfolio.consumer.id:am-portfolio-group-1}", containerFactory = "kafkaListenerContainerFactory", concurrency = "3", properties = "max.poll.records=1")
    public void consume(
            org.apache.kafka.clients.consumer.ConsumerRecord<String, String> record,
            Acknowledgment acknowledgment) {

        String message = record.value();
        long offset = record.offset();
        int partition = record.partition();
        String topic = record.topic();

        log.info("Received message from topic={} partition={} offset={}", topic, partition, offset);

        try {
            com.fasterxml.jackson.databind.JsonNode rootNode = objectMapper.readTree(message);

            // ── Determine message type ────────────────────────────────────────
            // TradePortfolioSyncEvent has eventType="TRADE_SYNC".
            // PortfolioUpdateEvent (Document Parser) has no eventType field.
            String eventType = rootNode.has("eventType") ? rootNode.get("eventType").asText() : null;

            if ("TRADE_SYNC".equals(eventType)) {
                // ── Trade-management path ─────────────────────────────────────
                com.portfolio.model.events.trade.TradePortfolioSyncEvent event = objectMapper.treeToValue(rootNode,
                        com.portfolio.model.events.trade.TradePortfolioSyncEvent.class);
                log.info(
                        "Parsed TradePortfolioSyncEvent: eventId={} source={} dataVersion={} id={} portfolioId={} action={}",
                        event.getEventId(), event.getSource(), event.getDataVersion(),
                        event.getId(), event.getPortfolioId(), event.getAction());

                // Use the producer-assigned eventId for stable deduplication (CloudEvents
                // standard).
                // Fall back to offset-based key for older messages that pre-date this field.
                String dedupKey = (event.getEventId() != null)
                        ? dedupKeyPrefix() + "eventId:" + event.getEventId()
                        : buildDedupKey("TRADE", event.getId(), offset, partition);

                if (isDuplicate(dedupKey)) {
                    log.warn("[DEDUP] Skipping already-processed Trade message: eventId={} id={} offset={}",
                            event.getEventId(), event.getId(), offset);
                    acknowledgment.acknowledge();
                    return;
                }

                processTradeMessage(event);
                markProcessed(dedupKey);

            } else if ("CAS_DOCUMENT".equals(eventType)) {
                CasDocumentEvent event = objectMapper.treeToValue(rootNode, CasDocumentEvent.class);
                String pid = event.getUserId() != null ? event.getUserId() : "cas-" + offset;
                log.info("Parsed CasDocumentEvent for userId={} asOf={}", event.getUserId(), event.getAsOfDate());
                String dedupKey = buildDedupKey("CAS", pid, offset, partition);
                if (isDuplicate(dedupKey)) {
                    log.warn("[DEDUP] Skipping already-processed CAS message: userId={} offset={}", pid, offset);
                    acknowledgment.acknowledge();
                    return;
                }
                casImportService.upsertFromEvent(event);
                if (event.getUserId() != null) {
                    portfolioHoldingsService.evictPaintCacheForUser(event.getUserId());
                    AccountsHubService.invalidateXirrCache(event.getUserId());
                }
                if (portfolioImportProgressRedisService != null && event.getImportId() != null) {
                    portfolioImportProgressRedisService.recordCasDocumentSaved(
                            event.getImportId(), event.getUserId(), event.getId() != null ? event.getId().toString() : null,
                            event.getImportExpectedPortfolioCount() != null ? event.getImportExpectedPortfolioCount() : 0,
                            Boolean.TRUE.equals(event.getImportRequiresCasDocument()));
                }
                markProcessed(dedupKey);

            } else if ("NPS_DOCUMENT".equals(eventType)) {
                NpsDocumentEvent event = objectMapper.treeToValue(rootNode, NpsDocumentEvent.class);
                String pid = event.getUserId() != null ? event.getUserId() : "nps-" + offset;
                log.info("Parsed NpsDocumentEvent for userId={} asOf={}", event.getUserId(), event.getAsOfDate());
                String dedupKey = buildDedupKey("NPS", pid, offset, partition);
                if (isDuplicate(dedupKey)) {
                    log.warn("[DEDUP] Skipping already-processed NPS message: userId={} offset={}", pid, offset);
                    acknowledgment.acknowledge();
                    return;
                }
                npsImportService.upsertFromEvent(event);
                if (event.getUserId() != null) {
                    portfolioHoldingsService.evictPaintCacheForUser(event.getUserId());
                    AccountsHubService.invalidateXirrCache(event.getUserId());
                }
                markProcessed(dedupKey);

            } else {
                // ── Document-parser path ──────────────────────────────────────
                // PortfolioUpdateEvent (Document Parser) carries 'portfolioId' or 'equities'.
                PortfolioUpdateEvent event = objectMapper.treeToValue(rootNode, PortfolioUpdateEvent.class);
                String pid = event.getPortfolioId() != null ? event.getPortfolioId()
                        : (event.getId() != null ? event.getId().toString() : "doc-" + offset);
                log.info("Parsed PortfolioUpdateEvent for portfolioId={} userId={}", pid, event.getUserId());

                String dedupKey = buildDedupKey("DOC", pid, offset, partition);
                if (isDuplicate(dedupKey)) {
                    log.warn("[DEDUP] Skipping already-processed Document message: portfolioId={} offset={}", pid,
                            offset);
                    acknowledgment.acknowledge();
                    return;
                }

                processDocumentMessage(event);
                markProcessed(dedupKey);
            }

            // Acknowledge ONLY after successful processing
            acknowledgment.acknowledge();
            log.info("Message acknowledged — topic={} partition={} offset={}", topic, partition, offset);

        } catch (PortfolioImportProgressRedisService.ProgressWriteException e) {
            log.warn("Retrying document event after progress write failure at topic={} partition={} offset={}",
                    topic, partition, offset);
            acknowledgment.nack(Duration.ofSeconds(5));
        } catch (Exception e) {
            // Do NOT acknowledge — let Kafka redeliver for retry.
            // The de-duplication key is NOT written on failure, so the retry
            // will be processed normally.
            log.error("Failed to process message at topic={} partition={} offset={}: {}",
                    topic, partition, offset, e.getMessage(), e);
        }
    }

    // ── Message processing ───────────────────────────────────────────────────

    private void attachFamilyMember(PortfolioUpdateEvent event) {
        if (event == null || event.getUserId() == null) {
            return;
        }
        if (event.getFamilyMemberId() != null && !event.getFamilyMemberId().isBlank()) {
            log.info("PortfolioUpdate already tagged familyMemberId={} portfolioId={} broker={}",
                    event.getFamilyMemberId(), event.getPortfolioId(), event.getBrokerType());
            return;
        }
        String source = event.getDocumentSource() != null && event.getDocumentSource().contains("NPS")
                ? "NPS"
                : "CAS";
        FamilyMember member = familyMemberService.resolveForImport(
                event.getUserId(),
                event.getIdentityMatch(),
                event.getHolderName(),
                event.getHolderEmail(),
                event.getHolderPan(),
                source);
        if (member != null) {
            event.setFamilyMemberId(member.getId());
            event.setFamilyMemberName(member.getDisplayName());
            log.info(
                    "Stamped familyMemberId={} name={} on PortfolioUpdate identityMatch={} holderEmail={} portfolioId={} broker={}",
                    member.getId(), member.getDisplayName(), event.getIdentityMatch(),
                    event.getHolderEmail(), event.getPortfolioId(), event.getBrokerType());
        } else if (event.getIdentityMatch() != null
                && "FAMILY".equalsIgnoreCase(event.getIdentityMatch().trim())) {
            log.warn(
                    "FAMILY identityMatch but no FamilyMember resolved userId={} holderEmail={} holderName={} portfolioId={} broker={}",
                    event.getUserId(), event.getHolderEmail(), event.getHolderName(),
                    event.getPortfolioId(), event.getBrokerType());
        }
    }

    private static boolean isUnresolvedFamily(PortfolioUpdateEvent event) {
        if (event == null || event.getIdentityMatch() == null
                || !"FAMILY".equalsIgnoreCase(event.getIdentityMatch().trim())) {
            return false;
        }
        return event.getFamilyMemberId() == null || event.getFamilyMemberId().isBlank();
    }

    private void processDocumentMessage(PortfolioUpdateEvent event) {
        attachFamilyMember(event);
        if (isUnresolvedFamily(event)) {
            log.warn(
                    "Skipping FAMILY upsert with no family member userId={} holderEmail={} holderName={} portfolioId={} broker={}",
                    event.getUserId(), event.getHolderEmail(), event.getHolderName(),
                    event.getPortfolioId(), event.getBrokerType());
            return;
        }
        PortfolioModelV1 portfolioModel = portfolioMapper.mapDocumentForBatchNormalization(event);
        // Batch ISIN→ticker normalize (same as HTTP /sync) before persist.
        // Must not block Mongo upsert + trade fan-out if Market Data is slow/down.
        try {
            portfolioEquitySymbolNormalizer.normalizePortfolio(portfolioModel);
        } catch (Exception e) {
            log.warn("ISIN normalize failed for portfolioId={} — continuing upsert/fan-out: {}",
                    event.getPortfolioId(), e.getMessage());
        }
        PortfolioModelV1 saved = portfolioService.upsertDocumentPortfolio(portfolioModel);
        if (saved != null && saved.getOwner() != null) {
            AccountsHubService.invalidateXirrCache(saved.getOwner());
            String portfolioId = saved.getId() != null ? saved.getId().toString() : null;
            if (portfolioHoldingsRedisService != null) {
                portfolioHoldingsRedisService.evictPortfolioHoldings(saved.getOwner(), portfolioId);
                if (saved.getFamilyMemberId() != null && !saved.getFamilyMemberId().isBlank()) {
                    portfolioHoldingsRedisService.evictPortfolioHoldings(
                            saved.getOwner(), "all:" + saved.getFamilyMemberId());
                }
            }
            portfolioHoldingsService.evictPaintCacheForUser(saved.getOwner());
            if (portfolioSummaryRedisService != null)
                portfolioSummaryRedisService.evictPortfolioSummary(saved.getOwner(), portfolioId);
            if (portfolioHeatmapRedisService != null)
                portfolioHeatmapRedisService.evictForUser(saved.getOwner());
            if (portfolioIntelligenceRedisService != null) {
                if (portfolioId != null) {
                    portfolioIntelligenceRedisService.evict(portfolioId);
                }
                portfolioIntelligenceRedisService.evictAggregateForUser(saved.getOwner());
            }
            if (activeMarketSymbolPublisher != null)
                activeMarketSymbolPublisher.publishFromPortfolio(saved);
            CompletableFuture.runAsync(() -> enqueueDocumentHistoryAndWarmIntraday(saved, portfolioId))
                    .exceptionally(error -> {
                        log.warn("[DOC] Chart warmup failed for portfolioId={}", portfolioId, error);
                        return null;
                    });
            PortfolioSummaryWarmService warm = summaryWarmService.getIfAvailable();
            if (warm != null) {
                warm.warmUserAsync(saved.getOwner());
            }
        }
        if (saved != null && portfolioImportProgressRedisService != null && event.getImportId() != null) {
            int holdingsCount = (event.getEquities() != null ? event.getEquities().size() : 0)
                    + (event.getMutualFunds() != null ? event.getMutualFunds().size() : 0);
            portfolioImportProgressRedisService.recordPortfolioSaved(
                    event.getImportId(), saved.getOwner(), event.getId() != null ? event.getId().toString() : null,
                    event.getImportExpectedPortfolioCount() != null ? event.getImportExpectedPortfolioCount() : 0,
                    holdingsCount, Boolean.TRUE.equals(event.getImportRequiresCasDocument()));
        }
        publishUpdate(saved, event.getSource(), event.getPortfolioId());
    }

    /**
     * After document/email upsert: kick daily history backfill and warm session
     * intraday
     * so chart TF 1D / 1Y can load without waiting for EOD.
     */
    private void enqueueDocumentHistoryAndWarmIntraday(PortfolioModelV1 saved, String portfolioId) {
        String owner = saved.getOwner();
        // Delete+resync mints a new UUID — attach prior chart days so UI is not empty
        // for ~1m+.
        if (portfolioId != null && saved.getBrokerType() != null) {
            try {
                int rebound = portfolioSnapshotService.rebindOrphanedBrokerSnapshots(
                        owner,
                        portfolioId,
                        saved.getBrokerType().name(),
                        saved.getName() != null ? saved.getName() : saved.getBrokerType().getCode());
                if (rebound > 0) {
                    log.info("[DOC] Rebound {} history day(s) onto portfolioId={} broker={}",
                            rebound, portfolioId, saved.getBrokerType());
                }
            } catch (Exception e) {
                log.warn("[DOC] Snapshot rebind failed userId={}: {}", owner, e.getMessage());
            }
        }
        try {
            List<PortfolioModelV1> existing = portfolioService.getPortfoliosByUserId(owner);
            boolean otherBrokers = existing != null && existing.stream()
                    .filter(p -> p.getPortfolioKind() == null || PortfolioKind.isBroker(p.getPortfolioKind()))
                    .anyMatch(p -> saved.getBrokerType() == null
                            || !java.util.Objects.equals(p.getBrokerType(), saved.getBrokerType()));
            HistoryJobMode mode = otherBrokers ? HistoryJobMode.MERGE_BROKER : HistoryJobMode.FULL;
            portfolioHistoryJobService.enqueue(owner, mode, portfolioId);
            log.info("[DOC] Enqueued history job userId={} mode={} portfolioId={} asOfHint={}",
                    owner, mode, portfolioId, saved.getCreatedAt());
        } catch (Exception e) {
            log.warn("[DOC] History enqueue failed userId={}: {}", owner, e.getMessage());
        }
        final String warmOwner = owner;
        final String warmPid = portfolioId;
        final String candleSymbolsCsv = holdingsSymbolsCsv(saved);
        CompletableFuture.runAsync(() -> {
            try {
                portfolioIntradayService.getIntraday(warmOwner, warmPid);
                log.info("[DOC] Intraday warm done userId={} portfolioId={}", warmOwner, warmPid);
            } catch (Exception e) {
                log.warn("[DOC] Intraday warm failed userId={}: {}", warmOwner, e.getMessage());
            }
            if (candleSymbolsCsv == null || candleSymbolsCsv.isBlank()) {
                return;
            }
            try {
                var status = intradayCandleWarmService.startWarm(null, candleSymbolsCsv);
                log.info("[DOC] Candle warm started userId={} portfolioId={} jobId={} symbols={}",
                        warmOwner, warmPid,
                        status != null ? status.getJobId() : null,
                        candleSymbolsCsv.split(",").length);
            } catch (Exception e) {
                log.warn("[DOC] Candle warm failed userId={}: {}", warmOwner, e.getMessage());
            }
        });
    }

    /**
     * Comma-separated tickers from saved equities (cap 80) for automatic candle
     * warm.
     */
    private static String holdingsSymbolsCsv(PortfolioModelV1 saved) {
        if (saved == null || saved.getEquityModels() == null || saved.getEquityModels().isEmpty()) {
            return null;
        }
        Set<String> symbols = new LinkedHashSet<>();
        for (var eq : saved.getEquityModels()) {
            if (eq == null || eq.getSymbol() == null) {
                continue;
            }
            String s = eq.getSymbol().trim().toUpperCase();
            if (!s.isEmpty()) {
                symbols.add(s);
            }
            if (symbols.size() >= 80) {
                break;
            }
        }
        if (symbols.isEmpty()) {
            return null;
        }
        return symbols.stream().collect(Collectors.joining(","));
    }

    private void processTradeMessage(com.portfolio.model.events.trade.TradePortfolioSyncEvent event) {
        PortfolioModelV1 portfolioModel = portfolioMapper.toPortfolioModelV1(event);

        if ("DELETE_PORTFOLIO".equals(portfolioModel.getLastTradeAction())) {
            String owner = portfolioModel.getOwner();
            // Trade payload: id = public portfolio UUID, portfolioId = display name.
            String portfolioName = event.getPortfolioId();
            String portfolioUuid = null;
            if (event.getId() != null && !event.getId().isBlank()) {
                try {
                    portfolioUuid = java.util.UUID.fromString(event.getId().trim()).toString();
                } catch (IllegalArgumentException ignored) {
                    log.warn("DELETE_PORTFOLIO event.id is not a UUID: {}", event.getId());
                }
            }
            if (owner == null || owner.isBlank()) {
                log.warn("Skipping DELETE_PORTFOLIO: owner is null for name={} uuid={}", portfolioName, portfolioUuid);
                return;
            }
            if (portfolioUuid == null && (portfolioName == null || portfolioName.isBlank())) {
                log.warn("Skipping DELETE_PORTFOLIO: no id/name to delete for owner={}", owner);
                return;
            }

            if (portfolioUuid != null) {
                brokerPortfolioDeleteService.deleteOwnedPortfolio(portfolioUuid, owner);
            } else {
                // Legacy Trade books identify the source by its display name. Resolve
                // and delete the exact owner's broker document through the same path as
                // HTTP deletion so cache eviction and canonical DELETE fan-out are not
                // skipped when event.id is not a UUID.
                try {
                    brokerPortfolioDeleteService.deleteOwnedLegacyPortfolio(portfolioName, owner);
                } catch (org.springframework.web.server.ResponseStatusException e) {
                    if (e.getStatusCode().value() != 409) {
                        throw e;
                    }
                    // The legacy event does not carry familyMemberId. Acknowledge an
                    // ambiguous name instead of retrying forever or deleting a family
                    // member's book. The owner can retry through the ID-based endpoint.
                    log.error("Skipping ambiguous legacy portfolio delete; owner={} name={} requires portfolio ID",
                            owner, portfolioName);
                }
            }
            return;
        }

        // Batch ISIN→ticker normalize (same as HTTP /sync) before persist —
        // Must not block Mongo upsert if Market Data is slow/down (same as document
        // path).
        try {
            portfolioEquitySymbolNormalizer.normalizePortfolio(portfolioModel);
        } catch (Exception e) {
            log.warn("ISIN normalize failed for trade portfolioId={} — continuing upsert: {}",
                    event.getId(), e.getMessage());
        }
        PortfolioModelV1 saved = portfolioService.updateTradePortfolio(portfolioModel);
        if (saved != null && saved.getOwner() != null) {
            AccountsHubService.invalidateXirrCache(saved.getOwner());
            portfolioHoldingsService.evictPaintCacheForUser(saved.getOwner());
            if (portfolioOverviewService != null) {
                portfolioOverviewService.evictUserCaches(saved.getOwner());
            }
            if (newUserPortfolioFallbackService != null) {
                newUserPortfolioFallbackService.evictListCache(saved.getOwner());
                try {
                    newUserPortfolioFallbackService.ensurePersonalDemoLifecycle(saved.getOwner());
                } catch (Exception e) {
                    log.warn("Demo lifecycle refresh after Trade sync failed: {}", e.getMessage());
                }
            }
            String portfolioId = saved.getId() != null ? saved.getId().toString() : null;
            if (portfolioHoldingsRedisService != null) {
                portfolioHoldingsRedisService.evictPortfolioHoldings(saved.getOwner(), portfolioId);
                if (saved.getFamilyMemberId() != null && !saved.getFamilyMemberId().isBlank()) {
                    portfolioHoldingsRedisService.evictPortfolioHoldings(
                            saved.getOwner(), "all:" + saved.getFamilyMemberId());
                }
            }
            if (portfolioSummaryRedisService != null)
                portfolioSummaryRedisService.evictPortfolioSummary(saved.getOwner(), portfolioId);
            if (portfolioHeatmapRedisService != null)
                portfolioHeatmapRedisService.evictForUser(saved.getOwner());
            if (portfolioIntelligenceRedisService != null) {
                if (portfolioId != null) {
                    portfolioIntelligenceRedisService.evict(portfolioId);
                }
                portfolioIntelligenceRedisService.evictAggregateForUser(saved.getOwner());
            }
            if (activeMarketSymbolPublisher != null)
                activeMarketSymbolPublisher.publishFromPortfolio(saved);
        }
        publishUpdate(saved, "TRADE", event.getId());
    }

    private void publishUpdate(PortfolioModelV1 saved, String source, String originalId) {
        if (saved != null) {
            portfolioEventPublisher.publishPortfolioUpdate(saved, source);
        } else {
            log.warn("[Consumer] Portfolio save returned null for source='{}', portfolioId='{}'. " +
                    "Event will NOT be published downstream.", source, originalId);
        }
    }

    // ── De-duplication helpers ────────────────────────────────────────────────

    /**
     * Builds a unique Redis key for this message.
     *
     * <p>
     * The key encodes: consumer-group + source + portfolioId + partition + offset.
     * Using the Kafka offset makes the key unique per physical message delivery
     * position,
     * which is the correct granularity for at-least-once deduplication.
     */
    private String buildDedupKey(String source, String portfolioId, long offset, int partition) {
        return dedupKeyPrefix() + consumerGroupId + ":" + source + ":" + portfolioId
                + ":p" + partition + ":o" + offset;
    }

    /**
     * Returns {@code true} if this message has already been successfully processed.
     * Fails open (returns {@code false}) if Redis is unavailable to avoid blocking
     * progress.
     */
    private boolean isDuplicate(String dedupKey) {
        if (stringRedisTemplate == null) {
            return false;
        }
        try {
            Boolean exists = stringRedisTemplate.hasKey(dedupKey);
            return Boolean.TRUE.equals(exists);
        } catch (Throwable e) {
            log.warn("[DEDUP] Redis check failed for key={} — treating as non-duplicate to avoid blocking: {}",
                    dedupKey, e.getMessage());
            return false; // Fail open: process the message rather than stalling
        }
    }

    /**
     * Marks a message as successfully processed in Redis with a TTL.
     * Fails silently if Redis is unavailable — the worst case is a single
     * re-process on restart.
     */
    private void markProcessed(String dedupKey) {
        if (stringRedisTemplate == null) {
            return;
        }
        try {
            stringRedisTemplate.opsForValue().set(dedupKey, "1", Duration.ofHours(DEDUP_TTL_HOURS));
            log.debug("[DEDUP] Marked as processed: {}", dedupKey);
        } catch (Throwable e) {
            log.warn("[DEDUP] Redis write failed for key={}: {}", dedupKey, e.getMessage());
        }
    }
}
