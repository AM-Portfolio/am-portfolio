package com.portfolio.service.portfolio;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.service.PortfolioService;
import com.portfolio.redis.service.PortfolioHoldingsRedisService;
import com.portfolio.redis.service.PortfolioIntelligenceRedisService;
import com.portfolio.redis.service.PortfolioSummaryRedisService;
import com.portfolio.service.event.PortfolioDeleteNotifier;
import com.portfolio.service.NewUserPortfolioFallbackService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BrokerPortfolioDeleteServiceTest {

    @Mock
    private PortfolioService portfolioService;
    @Mock
    private PortfolioHoldingsRedisService holdingsRedisService;
    @Mock
    private PortfolioSummaryRedisService summaryRedisService;
    @Mock
    private PortfolioIntelligenceRedisService intelligenceRedisService;
    @Mock
    private PortfolioDeleteNotifier deleteNotifier;
    @Mock
    private NewUserPortfolioFallbackService newUserPortfolioFallbackService;

    private BrokerPortfolioDeleteService service;

    @BeforeEach
    void setUp() {
        service = new BrokerPortfolioDeleteService(
                portfolioService,
                holdingsRedisService,
                summaryRedisService,
                intelligenceRedisService,
                deleteNotifier,
                null,
                newUserPortfolioFallbackService);
    }

    @Test
    void listPortfolioIdsForOwner_mapsOwnedUuids() {
        String ownerId = "owner-" + UUID.randomUUID();
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        PortfolioModelV1 a = new PortfolioModelV1();
        a.setId(id1);
        a.setOwner(ownerId);
        PortfolioModelV1 b = new PortfolioModelV1();
        b.setId(id2);
        b.setOwner(ownerId);
        when(portfolioService.getPortfoliosByUserId(ownerId)).thenReturn(List.of(a, b));

        List<String> ids = service.listPortfolioIdsForOwner(ownerId);

        assertEquals(List.of(id1.toString(), id2.toString()), ids);
    }

    @Test
    void listPortfolioIdsForOwner_emptyWhenNone() {
        when(portfolioService.getPortfoliosByUserId("owner-1")).thenReturn(Collections.emptyList());
        assertTrue(service.listPortfolioIdsForOwner("owner-1").isEmpty());
    }

    @Test
    void listPortfolioIdsForOwner_blankOwner_badRequest() {
        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> service.listPortfolioIdsForOwner(" "));
        assertEquals(400, ex.getStatusCode().value());
        verify(portfolioService, never()).getPortfoliosByUserId(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void legacyNameDeletesTheExactOwnersPublicIdAndNotifies() {
        UUID id = UUID.randomUUID();
        String name = "2 sources";
        String owner = "owner-1";
        when(portfolioService.deleteLegacyBrokerPortfoliosByOwnerAndName(owner, name)).thenReturn(List.of(id));

        service.deleteOwnedLegacyPortfolio(name, owner);

        verify(holdingsRedisService).evictPortfolioHoldings(owner, id.toString());
        verify(deleteNotifier).notifyDeleted(owner, id.toString(), name, "PORTFOLIO_HTTP_DELETE");
        verify(newUserPortfolioFallbackService).evictListCache(owner);
    }

    @Test
    void duplicateLegacyNamesDeleteEveryOwnerMatchedBrokerAndNotifyEachId() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        when(portfolioService.deleteLegacyBrokerPortfoliosByOwnerAndName("owner-1", "2 sources"))
                .thenReturn(List.of(first, second));

        service.deleteOwnedLegacyPortfolio("2 sources", "owner-1");

        verify(deleteNotifier).notifyDeleted("owner-1", first.toString(), "2 sources", "PORTFOLIO_HTTP_DELETE");
        verify(deleteNotifier).notifyDeleted("owner-1", second.toString(), "2 sources", "PORTFOLIO_HTTP_DELETE");
    }

    @Test
    void deleteOwnedPortfolio_deletesMongoEvictsCachesAndNotifies() {
        UUID portfolioId = UUID.randomUUID();
        String ownerId = "owner-" + UUID.randomUUID();
        String name = "BrokerBook-" + UUID.randomUUID().toString().substring(0, 8);

        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner(ownerId);
        portfolio.setName(name);

        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);

        when(portfolioService.deleteByOwnerAndPublicId(ownerId, portfolioId)).thenReturn(true);
        service.deleteOwnedPortfolio(portfolioId.toString(), ownerId);

        verify(portfolioService).deleteByOwnerAndPublicId(ownerId, portfolioId);
        verify(holdingsRedisService).evictPortfolioHoldings(ownerId, portfolioId.toString());
        verify(summaryRedisService).evictPortfolioSummary(ownerId, portfolioId.toString());
        verify(holdingsRedisService).evictPortfolioHoldings(ownerId, name);
        verify(summaryRedisService).evictPortfolioSummary(ownerId, name);
        verify(intelligenceRedisService).evict(portfolioId.toString());
        verify(intelligenceRedisService).evictAggregateForUser(ownerId);
        verify(newUserPortfolioFallbackService).evictListCache(ownerId);
        verify(deleteNotifier).notifyDeleted(
                eq(ownerId), eq(portfolioId.toString()), eq(name), eq("PORTFOLIO_HTTP_DELETE"));
    }

    @Test
    void deleteOwnedPortfolio_wrongOwner_forbidden() {
        UUID portfolioId = UUID.randomUUID();
        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner("other-owner");
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);

        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> service.deleteOwnedPortfolio(portfolioId.toString(), "caller-owner"));
        assertEquals(403, ex.getStatusCode().value());
        verify(portfolioService, never()).deleteByOwnerAndPublicId(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        verify(deleteNotifier, never()).notifyDeleted(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void deleteOwnedPortfolio_publicIdOfNonUuidDocument_deletesViaOwnerScan() {
        UUID publicId = UUID.nameUUIDFromBytes("507f1f77bcf86cd799439011".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String ownerId = "owner-1";
        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(publicId);
        portfolio.setOwner(ownerId);
        portfolio.setName("Upstox");

        when(portfolioService.getPortfolioById(publicId)).thenReturn(null);
        when(portfolioService.findByOwnerAndPublicId(ownerId, publicId)).thenReturn(portfolio);

        when(portfolioService.deleteByOwnerAndPublicId(ownerId, publicId)).thenReturn(true);
        service.deleteOwnedPortfolio(publicId.toString(), ownerId);

        verify(portfolioService).deleteByOwnerAndPublicId(ownerId, publicId);
        verify(deleteNotifier).notifyDeleted(
                eq(ownerId), eq(publicId.toString()), eq("Upstox"), eq("PORTFOLIO_HTTP_DELETE"));
    }

    @Test
    void deleteOwnedPortfolio_missing_notFound() {
        UUID portfolioId = UUID.randomUUID();
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(null);

        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> service.deleteOwnedPortfolio(portfolioId.toString(), "owner-1"));
        assertEquals(404, ex.getStatusCode().value());
    }

    @Test
    void deleteOwnedPortfolio_invalidId_badRequest() {
        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> service.deleteOwnedPortfolio("not-a-uuid", "owner-1"));
        assertEquals(400, ex.getStatusCode().value());
    }

    @Test
    void deleteOwnedPortfolio_blankOwner_unauthorized() {
        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> service.deleteOwnedPortfolio(UUID.randomUUID().toString(), "  "));
        assertEquals(401, ex.getStatusCode().value());
        verify(portfolioService, never()).getPortfolioById(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void deleteOwnedPortfolio_nameEqualsId_skipsDuplicateNameEvict() {
        UUID portfolioId = UUID.randomUUID();
        String ownerId = "owner-" + UUID.randomUUID();
        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner(ownerId);
        portfolio.setName(portfolioId.toString());
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);

        when(portfolioService.deleteByOwnerAndPublicId(ownerId, portfolioId)).thenReturn(true);
        service.deleteOwnedPortfolio(portfolioId.toString(), ownerId);

        verify(holdingsRedisService).evictPortfolioHoldings(ownerId, portfolioId.toString());
        verify(summaryRedisService).evictPortfolioSummary(ownerId, portfolioId.toString());
        // name == id → only one eviction pair
        org.mockito.Mockito.verify(holdingsRedisService, org.mockito.Mockito.times(1))
                .evictPortfolioHoldings(eq(ownerId), eq(portfolioId.toString()));
    }

    @Test
    void deleteOwnedPortfolio_withoutNotifier_stillDeletesMongo() {
        BrokerPortfolioDeleteService noNotifier = new BrokerPortfolioDeleteService(
                portfolioService,
                holdingsRedisService,
                summaryRedisService,
                intelligenceRedisService,
                null,
                null,
                null);
        UUID portfolioId = UUID.randomUUID();
        String ownerId = "owner-" + UUID.randomUUID();
        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner(ownerId);
        portfolio.setName("Book");
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);

        when(portfolioService.deleteByOwnerAndPublicId(ownerId, portfolioId)).thenReturn(true);
        noNotifier.deleteOwnedPortfolio(portfolioId.toString(), ownerId);

        verify(portfolioService).deleteByOwnerAndPublicId(ownerId, portfolioId);
        verify(deleteNotifier, never()).notifyDeleted(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }
}
