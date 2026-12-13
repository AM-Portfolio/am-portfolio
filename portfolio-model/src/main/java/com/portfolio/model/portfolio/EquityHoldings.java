package com.portfolio.model.portfolio;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
@lombok.NoArgsConstructor
@lombok.AllArgsConstructor
@JsonInclude(Include.NON_NULL)
public class EquityHoldings {
   private String isin;
   private String symbol;
   private String name;
   private String exchange;
   private String sector;
   private String industry;
   private String marketCap; // Formatted string (e.g. "1.5T")
   private Double marketCapValue; // Numeric value in billions/absolute
   private String marketCapCategory; // Large, Mid, Small

   // Portfolio context
   private String portfolioId; // Portfolio UUID for tracking source portfolio
   private String portfolioName; // Portfolio name for display purposes

   private Double quantity;
   private Double investmentCost;
   private Double currentValue;

   // Portfolio weight
   private Double weightInPortfolio; // Percentage of total portfolio value

   // Overall performance metrics
   private Double gainLoss;
   private Double gainLossPercentage;

   // Today's performance metrics
   private Double todayGainLoss;
   private Double todayGainLossPercentage;

   // Stock price metrics
   private Double averageBuyingPrice;
    /** Durable statement/import LTP when avg cost unknown — not overwritten by live enrich. */
    private Double importMarkPrice;
    private Double currentPrice;
    private Double percentageChange; // Stock price percentage change
    /** Newest tick/OHLC timestamp used for this holding's current price. */
    private java.time.LocalDateTime priceAsOf;

    /** Raw broker quantity (Kafka truth). */
   private Double rawQuantity;
   /** Sum of qty reserved into baskets. */
   private Double allocatedQuantity;
   /** Free qty = raw - allocated (used for basket create availability). */
   private Double availableQuantity;
   /** Short note e.g. "40 in Nifty IT · Zerodha". */
   private String allocationNote;

   /** EQUITY / COMMODITY / FIXED_INCOME / CASH — null/omit treated as EQUITY. */
   private String assetClass;

   /** LIVE / LAST / COST_BASIS — how {@link #currentPrice} was chosen. */
   private String priceSource;

   /** EQUITY / ETF / UNLISTED — product class for UI badges. */
   private String productClass;

   /** Exchange ticker when different from broker/ISIN {@link #symbol}. */
   private String tradingSymbol;

   @Builder.Default
   private List<EquityBrokerHolding> brokerPortfolios = new ArrayList<>();
}
