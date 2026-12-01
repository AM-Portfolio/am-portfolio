package com.portfolio.api;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.portfolio.service.scheduler.PortfolioEodFallbackScheduler;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;

@RestController
@RequestMapping("/v1/ops")
@RequiredArgsConstructor
@Slf4j
@Tag(name = "Portfolio Operations", description = "Administrative and operational endpoints")
public class PortfolioOpsController {

    private final PortfolioEodFallbackScheduler eodFallbackScheduler;

    @Operation(summary = "Manual EOD sync from OHLC", description = "Manually trigger EOD price sync from OHLC API for stale symbols")
    @PostMapping("/sync/eod-fallback")
    public ResponseEntity<Map<String, Object>> manualEodSync() {
        log.info("[Ops] Manual EOD fallback sync triggered");
        
        try {
            int updated = eodFallbackScheduler.manualSyncNow();
            
            return ResponseEntity.ok(Map.of(
                "success", true,
                "symbolsUpdated", updated,
                "message", "EOD fallback sync completed"
            ));
            
        } catch (Exception e) {
            log.error("[Ops] Manual EOD sync failed", e);
            return ResponseEntity.status(500).body(Map.of(
                "success", false,
                "error", e.getMessage()
            ));
        }
    }
}
