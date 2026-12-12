package com.portfolio.model.imports;

import java.time.Instant;

import lombok.Builder;
import lombok.Value;

/** Safe, owner-scoped progress response for a document portfolio import. */
@Value
@Builder
public class PortfolioImportStatus {
    String importId;
    String status;
    String stage;
    int completedPortfolios;
    int expectedPortfolios;
    int holdingsCount;
    boolean casDocumentReady;
    Instant updatedAt;
}
