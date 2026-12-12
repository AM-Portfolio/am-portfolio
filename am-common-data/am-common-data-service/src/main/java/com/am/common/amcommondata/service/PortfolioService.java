package com.am.common.amcommondata.service;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.enums.PortfolioKind;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public interface PortfolioService {
    List<PortfolioModelV1> getPortfoliosByUserId(String userId);
    /** Whether an owner has a closed-only imported trade book, excluded from live holdings. */
    boolean hasClosedTradeImport(String userId);
    PortfolioModelV1 getPortfolioById(UUID id);

    /**
     * Resolve the book the UI shows. {@code publicId} may be the Mongo {@code _id}
     * or the name-based UUID {@link com.am.common.amcommondata.mapper.PortfolioMapper}
     * exposes when {@code _id} is not a UUID.
     */
    PortfolioModelV1 findByOwnerAndPublicId(String ownerId, UUID publicId);

    boolean deleteByOwnerAndPublicId(String ownerId, UUID publicId);

    java.util.Optional<UUID> deleteLegacyBrokerByOwnerAndName(String ownerId, String name);

    /** Deletes all owner-owned BROKER documents sharing a legacy display-name identity. */
    List<UUID> deleteLegacyBrokerPortfoliosByOwnerAndName(String ownerId, String name);

    void deletePortfolioByIdAndOwner(String id, String owner);
    PortfolioModelV1 createPortfolio(PortfolioModelV1 portfolio);
    PortfolioModelV1 createBasketPortfolio(PortfolioModelV1 portfolio);
    PortfolioModelV1 upsertDocumentPortfolio(PortfolioModelV1 portfolioModel);
    PortfolioModelV1 savePortfolioDocument(PortfolioModelV1 portfolioModel);
    double getAllocatedQuantity(PortfolioModelV1 brokerPortfolio, String isin);
    double getAvailableQuantity(PortfolioModelV1 brokerPortfolio, String isin, Double rawQuantity);
    List<String> getAllUserIds();
    List<String> getActiveUserIds(LocalDate cutoffDate); // Returns only users active since cutoffDate
    PortfolioModelV1 updateTradePortfolio(PortfolioModelV1 portfolioModel);
    void updateLastLoginDate(String userId, LocalDate loginDate);
    void markBasketLineUnderfunded(String basketId, String isin, double gapQuantity);

    /** Active (non-DELETED) portfolios for owner with the given kind. */
    List<PortfolioModelV1> findByOwnerAndPortfolioKind(String owner, PortfolioKind kind);

    /** Soft-delete: set {@link PortfolioKind#DELETED}. No-op if missing or wrong owner. */
    void softDeletePortfolio(String id, String owner);

    /**
     * Restore a soft-deleted personal DEMO (or refresh an active DEMO) to {@link PortfolioKind#DEMO}
     * with assets copied from {@code template}. No-op / null if missing or wrong owner.
     */
    PortfolioModelV1 restoreSoftDeletedAsDemo(String id, String owner, PortfolioModelV1 template);

    /**
     * Replace one Option A class list (bonds | commodities | cash) on a BROKER portfolio.
     * Other class lists and equities are left unchanged.
     */
    PortfolioModelV1 replaceAssetClassList(UUID portfolioId, String ownerUserId, String assetClass,
            List<com.am.common.amcommondata.model.asset.AssetModel> items);
}
