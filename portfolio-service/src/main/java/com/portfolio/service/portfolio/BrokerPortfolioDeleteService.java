package com.portfolio.service.portfolio;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.enums.PortfolioKind;
import com.am.common.amcommondata.service.PortfolioService;
import com.portfolio.redis.service.PortfolioHoldingsRedisService;
import com.portfolio.redis.service.PortfolioIntelligenceRedisService;
import com.portfolio.redis.service.PortfolioSummaryRedisService;
import com.portfolio.service.event.PortfolioDeleteNotifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Synchronous broker-portfolio ops for HTTP + internal Trade callers:
 * ownership checks, delete (Mongo + caches + Kafka), and owner ID listing.
 * IDs come only from the caller (path / JWT / query); no hardcoded portfolio or
 * user ids.
 */
@Service
@Slf4j
public class BrokerPortfolioDeleteService {

    private static final String DELETE_SOURCE = "PORTFOLIO_HTTP_DELETE";

    private final PortfolioService portfolioService;
    @Nullable
    private final PortfolioHoldingsRedisService holdingsRedisService;
    @Nullable
    private final PortfolioSummaryRedisService summaryRedisService;
    @Nullable
    private final PortfolioIntelligenceRedisService intelligenceRedisService;
    @Nullable
    private final PortfolioDeleteNotifier deleteNotifier;
    @Nullable
    private final com.portfolio.service.cache.PortfolioCacheInvalidationService cacheInvalidationService;
    @Nullable
    private final com.portfolio.service.NewUserPortfolioFallbackService newUserPortfolioFallbackService;

    public BrokerPortfolioDeleteService(
            PortfolioService portfolioService,
            @Autowired(required = false) PortfolioHoldingsRedisService holdingsRedisService,
            @Autowired(required = false) PortfolioSummaryRedisService summaryRedisService,
            @Autowired(required = false) PortfolioIntelligenceRedisService intelligenceRedisService,
            @Autowired(required = false) PortfolioDeleteNotifier deleteNotifier,
            @Autowired(required = false) com.portfolio.service.cache.PortfolioCacheInvalidationService cacheInvalidationService,
            @Autowired(required = false) com.portfolio.service.NewUserPortfolioFallbackService newUserPortfolioFallbackService) {
        this.portfolioService = portfolioService;
        this.holdingsRedisService = holdingsRedisService;
        this.summaryRedisService = summaryRedisService;
        this.intelligenceRedisService = intelligenceRedisService;
        this.deleteNotifier = deleteNotifier;
        this.cacheInvalidationService = cacheInvalidationService;
        this.newUserPortfolioFallbackService = newUserPortfolioFallbackService;
    }

    /**
     * Portfolio UUIDs owned by {@code ownerId} — used by internal reconcile /
     * orphan guards.
     */
    public List<String> listPortfolioIdsForOwner(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ownerId required");
        }
        List<PortfolioModelV1> portfolios = portfolioService.getPortfoliosByUserId(ownerId);
        if (portfolios == null || portfolios.isEmpty()) {
            return List.of();
        }
        List<String> ids = portfolios.stream()
                .filter(Objects::nonNull)
                .map(PortfolioModelV1::getId)
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .collect(Collectors.toList());
        log.info("Listed portfolio ids for ownerId={} count={}", ownerId, ids.size());
        return ids;
    }

    /**
     * Direct Mongo id first, then the name-based public id the list API returns.
     */
    private PortfolioModelV1 resolveOwnedPortfolio(UUID publicId, String ownerId) {
        PortfolioModelV1 portfolio = portfolioService.getPortfolioById(publicId);
        if (portfolio != null) {
            return portfolio;
        }
        return portfolioService.findByOwnerAndPublicId(ownerId, publicId);
    }

    /**
     * Ownership + broker-kind check used by internal verify and before delete.
     */
    public void assertOwnedBrokerPortfolio(String portfolioId, String ownerId) {
        requireOwnedBrokerPortfolio(portfolioId, ownerId);
    }

    private PortfolioModelV1 requireOwnedBrokerPortfolio(String portfolioId, String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing user");
        }
        final UUID id;
        try {
            id = UUID.fromString(portfolioId);
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid portfolioId");
        }

        PortfolioModelV1 portfolio = resolveOwnedPortfolio(id, ownerId);
        if (portfolio == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Portfolio not found");
        }
        if (!ownerId.equals(portfolio.getOwner())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not owner of portfolio");
        }
        // This endpoint is broker-only — never wipe baskets via DELETE /{portfolioId}.
        if (PortfolioKind.isBasket(portfolio.getPortfolioKind())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Basket portfolios cannot be deleted via broker delete");
        }
        return portfolio;
    }

    /**
     * @param portfolioId path UUID
     * @param ownerId     authenticated user id
     */
    public void deleteOwnedPortfolio(String portfolioId, String ownerId) {
        PortfolioModelV1 portfolio = requireOwnedBrokerPortfolio(portfolioId, ownerId);
        final UUID id = UUID.fromString(portfolioId);

        if (!portfolioService.deleteByOwnerAndPublicId(ownerId, id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Portfolio changed before deletion");
        }

        finishBrokerDeletion(ownerId, id.toString(), portfolio.getName(), portfolio.getFamilyMemberId());
    }

    private void finishBrokerDeletion(String ownerId, String idStr, String name, String familyMemberId) {
        // The portfolio list and Demo eligibility are cached in-process for 30s.
        // A deletion must clear both before the next list read, otherwise the
        // deleted broker card can linger and Demo remains hidden after the last
        // real broker is removed.
        if (newUserPortfolioFallbackService != null) {
            newUserPortfolioFallbackService.evictListCache(ownerId);
        }

        // Phase 2.2 Sprint 1: Use centralized cache invalidation if available
        if (cacheInvalidationService != null) {
            cacheInvalidationService.invalidateAfterBookDelete(ownerId, idStr, name, familyMemberId);
        } else {
            if (holdingsRedisService != null)
                holdingsRedisService.evictPortfolioHoldings(ownerId, idStr);
            if (summaryRedisService != null)
                summaryRedisService.evictPortfolioSummary(ownerId, idStr);
            if (name != null && !name.isBlank() && !name.equals(idStr)) {
                if (holdingsRedisService != null)
                    holdingsRedisService.evictPortfolioHoldings(ownerId, name);
                if (summaryRedisService != null)
                    summaryRedisService.evictPortfolioSummary(ownerId, name);
            }
            if (intelligenceRedisService != null) {
                intelligenceRedisService.evict(idStr);
                intelligenceRedisService.evictAggregateForUser(ownerId);
            }
        }

        if (deleteNotifier != null) {
            deleteNotifier.notifyDeleted(ownerId, idStr, name, DELETE_SOURCE);
        } else {
            log.warn(
                    "PortfolioDeleteNotifier unavailable — Mongo deleted but outbound DELETE not published portfolioId={}",
                    idStr);
        }

        log.info("Broker portfolio deleted portfolioId={} ownerId={} name={} (complete eviction={})",
                idStr, ownerId, name, cacheInvalidationService != null);
    }

    public void deleteOwnedLegacyPortfolio(String name, String ownerId) {
        if (ownerId == null || ownerId.isBlank() || name == null || name.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Portfolio name and owner are required");
        }
        try {
            List<UUID> deletedIds = portfolioService.deleteLegacyBrokerPortfoliosByOwnerAndName(ownerId, name);
            if (deletedIds.isEmpty()) {
                // A retry after a partially completed delete can find no Mongo
                // rows but still needs to clear cached list/Demo eligibility.
                if (newUserPortfolioFallbackService != null) {
                    newUserPortfolioFallbackService.evictListCache(ownerId);
                }
                log.info("No owner-owned broker portfolio found for legacy name delete");
            } else {
                for (UUID id : deletedIds) {
                    finishBrokerDeletion(ownerId, id.toString(), name, null);
                }
            }
        } catch (org.springframework.dao.IncorrectResultSizeDataAccessException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Unable to safely resolve legacy portfolio name", e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Portfolio name matches multiple portfolio identities; delete by portfolio ID", e);
        }
    }

    /**
     * Same as {@link #deleteOwnedPortfolio} but accepts Mongo string ids (UUID or
     * ObjectId).
     * Used when cascading soft-family deletes where books were created from
     * document fan-out.
     */
    public void deleteOwnedPortfolioByDocumentId(String portfolioId, String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing user");
        }
        if (portfolioId == null || portfolioId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid portfolioId");
        }

        PortfolioModelV1 portfolio = null;
        try {
            portfolio = portfolioService.getPortfolioById(UUID.fromString(portfolioId));
        } catch (IllegalArgumentException ignored) {
            // non-UUID Mongo id — resolve via owner scan below
        }
        if (portfolio == null) {
            java.util.List<PortfolioModelV1> owned = portfolioService.getPortfoliosByUserId(ownerId);
            if (owned != null) {
                for (PortfolioModelV1 p : owned) {
                    if (p != null && p.getId() != null && portfolioId.equals(p.getId().toString())) {
                        portfolio = p;
                        break;
                    }
                }
            }
        }
        if (portfolio == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Portfolio not found");
        }
        if (!ownerId.equals(portfolio.getOwner())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not owner of portfolio");
        }
        if (PortfolioKind.isBasket(portfolio.getPortfolioKind())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Basket portfolios cannot be deleted via broker delete");
        }

        String name = portfolio.getName();
        String idStr = portfolio.getId() != null ? portfolio.getId().toString() : portfolioId;
        String familyMemberId = portfolio.getFamilyMemberId();

        // Phase 2.1 Sprint 1: Hard delete Mongo first
        portfolioService.deletePortfolioByIdAndOwner(idStr, ownerId);

        // Phase 2.2 Sprint 1: Use centralized cache invalidation if available
        if (cacheInvalidationService != null) {
            cacheInvalidationService.invalidateAfterBookDelete(ownerId, idStr, name, familyMemberId);
        } else {
            if (holdingsRedisService != null)
                holdingsRedisService.evictPortfolioHoldings(ownerId, idStr);
            if (summaryRedisService != null)
                summaryRedisService.evictPortfolioSummary(ownerId, idStr);
            if (name != null && !name.isBlank() && !name.equals(idStr)) {
                if (holdingsRedisService != null)
                    holdingsRedisService.evictPortfolioHoldings(ownerId, name);
                if (summaryRedisService != null)
                    summaryRedisService.evictPortfolioSummary(ownerId, name);
            }
            if (intelligenceRedisService != null) {
                intelligenceRedisService.evict(idStr);
                intelligenceRedisService.evictAggregateForUser(ownerId);
            }
        }

        if (deleteNotifier != null) {
            deleteNotifier.notifyDeleted(ownerId, idStr, name, DELETE_SOURCE);
        } else {
            log.warn(
                    "PortfolioDeleteNotifier unavailable — Mongo deleted but outbound DELETE not published portfolioId={}",
                    idStr);
        }

        log.info("Broker portfolio deleted (document id) portfolioId={} ownerId={} name={} (complete eviction={})",
                idStr, ownerId, name, cacheInvalidationService != null);
    }
}
