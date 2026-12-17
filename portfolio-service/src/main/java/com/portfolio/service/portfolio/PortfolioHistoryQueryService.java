package com.portfolio.service.portfolio;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import com.am.common.amcommondata.model.PortfolioSnapshotModel;
import com.am.common.amcommondata.service.PortfolioSnapshotService;
import com.portfolio.model.TimeInterval;
import com.portfolio.model.history.HistoryJobMode;
import com.portfolio.model.history.HistoryJobPhase;
import com.portfolio.model.history.HistoryStatus;
import com.portfolio.model.history.PortfolioHistoryResponse;
import com.portfolio.model.history.PortfolioHistoryStatusResponse;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.service.PortfolioDashboardService;
import com.portfolio.service.scheduler.PortfolioHistoryJobService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
public class PortfolioHistoryQueryService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final PortfolioSnapshotService portfolioSnapshotService;
    private final PortfolioDashboardService portfolioDashboardService;
    private final PortfolioHistoryJobService portfolioHistoryJobService;

    public PortfolioHistoryResponse getPortfolioHistory(
            String userId,
            String portfolioId,
            String persona,
            String timeFrame) {
        CompletableFuture<PortfolioSummaryV1> liveFut = CompletableFuture.supplyAsync(
                () -> portfolioId != null
                        ? portfolioDashboardService.overviewPortfolio(userId, portfolioId, TimeInterval.ONE_DAY)
                        : portfolioDashboardService.overviewPortfolio(userId, TimeInterval.ONE_DAY, persona));

        List<PortfolioSnapshotModel> history = portfolioSnapshotService.getHistory(userId, portfolioId, timeFrame);
        history = withLiveTodayPoint(userId, portfolioId, persona, timeFrame, history, liveFut);
        return toHistoryResponse(userId, history);
    }

    private List<PortfolioSnapshotModel> withLiveTodayPoint(
            String userId,
            String portfolioId,
            String persona,
            String timeFrame,
            List<PortfolioSnapshotModel> history,
            CompletableFuture<PortfolioSummaryV1> liveFut) {
        List<PortfolioSnapshotModel> result = history != null ? new ArrayList<>(history) : new ArrayList<>();
        if ("1W".equalsIgnoreCase(timeFrame) && result.size() < 2) {
            List<PortfolioSnapshotModel> month = portfolioSnapshotService.getHistory(userId, portfolioId, "1M");
            if (month != null && !month.isEmpty()) {
                int from = Math.max(0, month.size() - 7);
                result = new ArrayList<>(month.subList(from, month.size()));
            }
        }
        LocalDate today = LocalDate.now(IST);
        LocalDate lastDate = result.isEmpty() ? null : result.get(result.size() - 1).getSnapshotDate();
        if (lastDate == null || lastDate.isBefore(today)) {
            if (lastDate != null && lastDate.isBefore(today.minusDays(1))) {
                try {
                    portfolioHistoryJobService.enqueue(userId, HistoryJobMode.GAP, portfolioId);
                } catch (Exception e) {
                    log.debug("History GAP catchup enqueue skipped for user={}: {}", userId, e.getMessage());
                }
            }
            try {
                PortfolioSummaryV1 live = liveFut != null
                        ? liveFut.get(5, TimeUnit.SECONDS)
                        : (portfolioId != null
                                ? portfolioDashboardService.overviewPortfolio(userId, portfolioId, TimeInterval.ONE_DAY)
                                : portfolioDashboardService.overviewPortfolio(userId, TimeInterval.ONE_DAY, persona));
                if (live != null && live.getCurrentValue() != null && live.getCurrentValue() > 0) {
                    result.add(PortfolioSnapshotModel.builder()
                            .snapshotDate(today)
                            .totalUserWealth(live.getCurrentValue())
                            .totalUserWealthOpen(live.getCurrentValue())
                            .totalUserWealthHigh(live.getCurrentValue())
                            .totalUserWealthLow(live.getCurrentValue())
                            .totalUserInvestment(live.getInvestmentValue())
                            .totalUserGainLoss(live.getTotalGainLoss())
                            .totalUserGainLossPercentage(live.getTotalGainLossPercentage())
                            .build());
                }
            } catch (Exception e) {
                log.debug("Live today point append skipped for user={}: {}", userId, e.getMessage());
            }
        }
        return result;
    }

    private PortfolioHistoryResponse toHistoryResponse(String userId, List<PortfolioSnapshotModel> points) {
        PortfolioHistoryStatusResponse status;
        try {
            status = portfolioHistoryJobService.getStatus(userId);
        } catch (Exception e) {
            log.warn("PortfolioHistoryQueryService - history status lookup failed userId={}: {}", userId, e.getMessage());
            status = PortfolioHistoryStatusResponse.builder()
                    .historyStatus(points.isEmpty() ? HistoryStatus.EMPTY : HistoryStatus.READY)
                    .phase(HistoryJobPhase.READY)
                    .coverageDays(points.size())
                    .build();
        }
        HistoryStatus hs = status.getHistoryStatus();
        if (hs == null || hs == HistoryStatus.EMPTY) {
            hs = points.isEmpty() ? HistoryStatus.EMPTY : HistoryStatus.READY;
        }
        if (status.getPhase() != null
                && status.getPhase() != HistoryJobPhase.READY
                && status.getPhase() != HistoryJobPhase.FAILED) {
            hs = HistoryStatus.BUILDING;
        }
        return PortfolioHistoryResponse.builder()
                .points(points)
                .historyStatus(hs)
                .phase(status.getPhase())
                .startedAt(status.getStartedAt())
                .historyFrom(status.getHistoryFrom())
                .historyTo(status.getHistoryTo())
                .coverageDays(status.getCoverageDays())
                .build();
    }
}
