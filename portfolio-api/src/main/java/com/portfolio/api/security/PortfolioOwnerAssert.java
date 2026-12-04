package com.portfolio.api.security;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.service.PortfolioService;
import com.am.security.context.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Asserts the authenticated user owns the portfolio identified by {@code portfolioId}.
 * Reuse on all {@code /v1/analytics/portfolio/{portfolioId}/**} routes (advanced, intelligence, stress, what-if).
 */
@Component
@RequiredArgsConstructor
public class PortfolioOwnerAssert {

    private static final long OWNER_L1_TTL_MS = 30_000L;

    private record CachedOwnedPortfolio(PortfolioModelV1 portfolio, long expiresAtMs) {
    }

    private final PortfolioService portfolioService;
    private final ConcurrentHashMap<String, CachedOwnedPortfolio> ownerCache = new ConcurrentHashMap<>();

    /**
     * @return the loaded portfolio when the caller is the owner
     * @throws ResponseStatusException 400 invalid id, 404 missing, 403 not owner
     */
    public PortfolioModelV1 requireOwner(String portfolioId) {
        String userId = UserContext.getUserIdOrThrow();
        final UUID id;
        try {
            id = UUID.fromString(portfolioId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid portfolioId");
        }

        String cacheKey = userId + "|" + id;
        CachedOwnedPortfolio cached = ownerCache.get(cacheKey);
        if (cached != null && cached.expiresAtMs() > System.currentTimeMillis()) {
            return cached.portfolio();
        }

        PortfolioModelV1 portfolio = portfolioService.getPortfolioById(id);
        if (portfolio == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Portfolio not found");
        }
        if (!userId.equals(portfolio.getOwner())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not owner of portfolio");
        }
        ownerCache.put(cacheKey, new CachedOwnedPortfolio(portfolio, System.currentTimeMillis() + OWNER_L1_TTL_MS));
        return portfolio;
    }
}
