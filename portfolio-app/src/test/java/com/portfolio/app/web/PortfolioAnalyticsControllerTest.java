package com.portfolio.app.web;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.service.PortfolioService;
import com.am.security.context.UserContext;
import com.portfolio.analytics.intelligence.PortfolioIntelligenceService;
import com.portfolio.analytics.service.providers.portfolio.PortfolioAnalyticsFacade;
import com.portfolio.api.PortfolioAnalyticsController;
import com.portfolio.api.exception.GlobalExceptionHandler;
import com.portfolio.api.exception.ResponseStatusExceptionAdvice;
import com.portfolio.api.security.PortfolioOwnerAssert;
import com.portfolio.model.analytics.intelligence.PortfolioIntelligenceResponse;
import com.portfolio.model.analytics.response.AdvancedAnalyticsResponse;
import com.portfolio.service.PortfolioDashboardService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Ownership gate for POST /v1/analytics/portfolio/{id}/** (P1 + intelligence).
 */
@WebMvcTest(PortfolioAnalyticsController.class)
@ContextConfiguration(classes = {
        PortfolioAnalyticsController.class,
        GlobalExceptionHandler.class,
        ResponseStatusExceptionAdvice.class,
        PortfolioOwnerAssert.class
})
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("web-test")
class PortfolioAnalyticsControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private PortfolioAnalyticsFacade portfolioAnalyticsFacade;

    @MockBean
    private PortfolioDashboardService portfolioDashboardService;

    @MockBean
    private PortfolioService portfolioService;

    @MockBean
    private PortfolioIntelligenceService portfolioIntelligenceService;

    @MockBean
    private com.portfolio.analytics.service.HeatmapLookthroughService heatmapLookthroughService;

    @MockBean
    private com.portfolio.analytics.intelligence.AggregatePortfolioLoader aggregatePortfolioLoader;

    @MockBean
    private com.portfolio.redis.service.PortfolioIntelligenceRedisService portfolioIntelligenceRedisService;

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void allIntelligence_redisHit_skipsMerge() throws Exception {
        String owner = "caller-user";
        UserContext.setUserId(owner);
        String cacheKey = "user:" + owner + ":all";
        when(portfolioIntelligenceRedisService.get(cacheKey))
                .thenReturn(java.util.Optional.of(
                        PortfolioIntelligenceResponse.builder().portfolioId("ALL").build()));

        mockMvc.perform(post("/v1/analytics/portfolio/all/intelligence")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        verify(aggregatePortfolioLoader, never()).loadMerged(anyString());
        verify(portfolioIntelligenceService, never()).intelligence(anyString(), any());
    }

    @Test
    void allIntelligence_redisMiss_loadsMerge() throws Exception {
        String owner = "caller-user";
        UserContext.setUserId(owner);
        String cacheKey = "user:" + owner + ":all";
        PortfolioModelV1 merged = new PortfolioModelV1();
        when(portfolioIntelligenceRedisService.get(cacheKey)).thenReturn(java.util.Optional.empty());
        when(aggregatePortfolioLoader.loadMerged(owner)).thenReturn(merged);
        when(portfolioIntelligenceService.intelligence(eq(cacheKey), eq(merged)))
                .thenReturn(PortfolioIntelligenceResponse.builder().portfolioId("ALL").build());

        mockMvc.perform(post("/v1/analytics/portfolio/all/intelligence")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        verify(aggregatePortfolioLoader).loadMerged(owner);
        verify(portfolioIntelligenceService).intelligence(eq(cacheKey), eq(merged));
    }

    @Test
    void advanced_nonOwner_returns403() throws Exception {
        UUID portfolioId = UUID.randomUUID();
        UserContext.setUserId("caller-user");

        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner("other-owner");
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);

        mockMvc.perform(post("/v1/analytics/portfolio/{portfolioId}/advanced", portfolioId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        verify(portfolioAnalyticsFacade, never()).calculateAdvancedAnalytics(any());
    }

    @Test
    void advanced_owner_returns200() throws Exception {
        UUID portfolioId = UUID.randomUUID();
        String owner = "caller-user";
        UserContext.setUserId(owner);

        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner(owner);
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);
        when(portfolioAnalyticsFacade.calculateAdvancedAnalytics(any()))
                .thenReturn(new AdvancedAnalyticsResponse());

        mockMvc.perform(post("/v1/analytics/portfolio/{portfolioId}/advanced", portfolioId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        verify(portfolioAnalyticsFacade).calculateAdvancedAnalytics(any());
    }

    @Test
    void advanced_missingPortfolio_returns404() throws Exception {
        UUID portfolioId = UUID.randomUUID();
        UserContext.setUserId("caller-user");
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(null);

        mockMvc.perform(post("/v1/analytics/portfolio/{portfolioId}/advanced", portfolioId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound());

        verify(portfolioAnalyticsFacade, never()).calculateAdvancedAnalytics(any());
    }

    @Test
    void intelligence_nonOwner_returns403() throws Exception {
        UUID portfolioId = UUID.randomUUID();
        UserContext.setUserId("caller-user");

        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner("other-owner");
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);

        mockMvc.perform(post("/v1/analytics/portfolio/{portfolioId}/intelligence", portfolioId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        verify(portfolioIntelligenceService, never()).intelligence(anyString(), any());
    }

    @Test
    void intelligence_owner_returns200() throws Exception {
        UUID portfolioId = UUID.randomUUID();
        String owner = "caller-user";
        UserContext.setUserId(owner);

        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner(owner);
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);
        when(portfolioIntelligenceService.intelligence(eq(portfolioId.toString()), any()))
                .thenReturn(PortfolioIntelligenceResponse.builder().portfolioId(portfolioId.toString()).build());

        mockMvc.perform(post("/v1/analytics/portfolio/{portfolioId}/intelligence", portfolioId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        verify(portfolioIntelligenceService).intelligence(eq(portfolioId.toString()), any());
    }

    @Test
    void stress_nonOwner_returns403() throws Exception {
        UUID portfolioId = UUID.randomUUID();
        UserContext.setUserId("caller-user");

        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner("other-owner");
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);

        mockMvc.perform(post("/v1/analytics/portfolio/{portfolioId}/stress", portfolioId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"preset\":\"NIFTY_DOWN_10\"}"))
                .andExpect(status().isForbidden());

        verify(portfolioIntelligenceService, never()).stress(anyString(), any(), any());
    }

    @Test
    void whatIf_nonOwner_returns403() throws Exception {
        UUID portfolioId = UUID.randomUUID();
        UserContext.setUserId("caller-user");

        PortfolioModelV1 portfolio = new PortfolioModelV1();
        portfolio.setId(portfolioId);
        portfolio.setOwner("other-owner");
        when(portfolioService.getPortfolioById(portfolioId)).thenReturn(portfolio);

        mockMvc.perform(post("/v1/analytics/portfolio/{portfolioId}/what-if", portfolioId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"ADD_INVESTMENT\",\"symbol\":\"TCS\",\"amountInr\":1000}"))
                .andExpect(status().isForbidden());

        verify(portfolioIntelligenceService, never()).whatIf(anyString(), any(), any());
    }
}
