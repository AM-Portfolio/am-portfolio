package com.am.common.amcommondata.service;

import com.am.common.amcommondata.document.portfolio.PortfolioDocument;
import com.am.common.amcommondata.mapper.PortfolioMapper;
import com.am.common.amcommondata.model.enums.PortfolioKind;
import com.am.common.amcommondata.repository.ledger.AllocationLedgerRepository;
import com.am.common.amcommondata.repository.portfolio.PortfolioDocumentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioServiceImplPublicIdDeleteTest {

    @Mock
    private PortfolioDocumentRepository portfolioDocumentRepository;
    @Mock
    private AllocationLedgerRepository allocationLedgerRepository;

    private PortfolioServiceImpl portfolioService;
    private final PortfolioMapper portfolioMapper = new PortfolioMapper();

    @BeforeEach
    void setUp() {
        portfolioService = new PortfolioServiceImpl(
                portfolioDocumentRepository, portfolioMapper, allocationLedgerRepository);
    }

    @Test
    void legacyNameDeleteRemovesTheBrokerDocumentAndLeavesTheBasket() {
        String owner = "user-1";
        String name = "2 sources";
        String documentId = "507f1f77bcf86cd799439011";
        PortfolioDocument broker = PortfolioDocument.builder()
                .id(documentId).owner(owner).name(name).portfolioKind(PortfolioKind.BROKER).build();
        PortfolioDocument basket = PortfolioDocument.builder()
                .id("507f1f77bcf86cd799439012").owner(owner).name(name).portfolioKind(PortfolioKind.BASKET).build();
        when(portfolioDocumentRepository.findByOwnerAndName(owner, name)).thenReturn(List.of(broker, basket));

        UUID actual = portfolioService.deleteLegacyBrokerByOwnerAndName(owner, name).orElseThrow();

        org.junit.jupiter.api.Assertions.assertEquals(portfolioMapper.toPublicId(documentId), actual);
        verify(portfolioDocumentRepository).delete(broker);
        verify(portfolioDocumentRepository, never()).delete(basket);
    }

    @Test
    void deleteByPublicIdRemovesObjectIdDocument() {
        String objectId = "507f1f77bcf86cd799439011";
        UUID publicId = UUID.nameUUIDFromBytes(objectId.getBytes(StandardCharsets.UTF_8));
        PortfolioDocument doc = PortfolioDocument.builder()
                .id(objectId)
                .owner("user-1")
                .name("Upstox")
                .build();

        when(portfolioDocumentRepository.findByOwner("user-1")).thenReturn(List.of(doc));

        org.junit.jupiter.api.Assertions.assertTrue(portfolioService.deleteByOwnerAndPublicId("user-1", publicId));

        verify(portfolioDocumentRepository).delete(doc);
    }

    @Test
    void deleteDoesNotRemoveAnotherOwnersBook() {
        String objectId = "507f1f77bcf86cd799439011";
        UUID publicId = UUID.nameUUIDFromBytes(objectId.getBytes(StandardCharsets.UTF_8));
        when(portfolioDocumentRepository.findByOwner("other")).thenReturn(List.of());

        org.junit.jupiter.api.Assertions.assertFalse(portfolioService.deleteByOwnerAndPublicId("other", publicId));

        verify(portfolioDocumentRepository, never()).delete(org.mockito.ArgumentMatchers.any());
    }
}
