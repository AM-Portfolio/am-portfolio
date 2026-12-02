package com.am.common.amcommondata.document.price;

import java.time.LocalDateTime;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "stock_prices_cache")
public class StockPriceDocument {
    @Id
    private String symbol;
    private Double lastPrice;
    private Double previousClose;
    /** IST trading date (yyyy-MM-dd) of the session that previousClose belongs to. String avoids Mongo Date UTC/IST shift. */
    private String previousCloseDate;
    private Double openPrice;
    private Double highPrice;
    private Double lowPrice;
    /** Kafka day move when present (same basis as previousClose). */
    private Double change;
    private Double changePercent;
    private String exchange;
    private Long timestamp;
    private LocalDateTime updatedAt;
}
