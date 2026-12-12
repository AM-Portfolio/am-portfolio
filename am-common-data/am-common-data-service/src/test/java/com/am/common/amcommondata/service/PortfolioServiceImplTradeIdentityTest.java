package com.am.common.amcommondata.service;

import com.am.common.amcommondata.document.asset.equity.EquityDocument;
import com.am.common.amcommondata.document.common.AuditMetadata;
import com.am.common.amcommondata.document.portfolio.PortfolioDocument;
import com.am.common.amcommondata.mapper.PortfolioMapper;
import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.asset.equity.EquityModel;
import com.am.common.amcommondata.model.enums.BrokerType;
import com.am.common.amcommondata.model.enums.PortfolioKind;
import com.am.common.amcommondata.repository.ledger.AllocationLedgerRepository;
import com.am.common.amcommondata.repository.portfolio.PortfolioDocumentRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioServiceImplTradeIdentityTest {

    @Mock
    private PortfolioDocumentRepository portfolioDocumentRepository;
    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private AllocationLedgerRepository allocationLedgerRepository;

    @InjectMocks
    private PortfolioServiceImpl portfolioService;

    @Test
    void updateTradePortfolio_uuidMiss_fallsBackToExistingBrokerIdentity() {
        UUID incomingId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        PortfolioModelV1 incoming = tradeBook(incomingId, "Zerodha", BrokerType.ZERODHA, null, null);

        PortfolioDocument existing = brokerDoc(
                "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
                "Zerodha",
                BrokerType.ZERODHA,
                null,
                null);

        when(portfolioDocumentRepository.findById(incomingId.toString())).thenReturn(Optional.empty());
        when(portfolioDocumentRepository.findByOwnerAndBrokerType("user-1", BrokerType.ZERODHA))
                .thenReturn(List.of(existing));
        stubMapperRoundTrip();

        portfolioService.updateTradePortfolio(incoming);

        ArgumentCaptor<PortfolioDocument> captor = ArgumentCaptor.forClass(PortfolioDocument.class);
        verify(portfolioDocumentRepository).save(captor.capture());
        verify(portfolioDocumentRepository, never()).delete(any());
        assertEquals(existing.getId(), captor.getValue().getId());
        assertEquals("Zerodha", captor.getValue().getName());
    }

    @Test
    void updateTradePortfolio_familyBook_doesNotTakeOverPrimary() {
        UUID incomingId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
        PortfolioModelV1 incoming = tradeBook(incomingId, "Groww", BrokerType.GROWW, "fm-1", null);

        PortfolioDocument primary = brokerDoc(
                "dddddddd-dddd-dddd-dddd-dddddddddddd",
                "Groww",
                BrokerType.GROWW,
                null,
                null);

        when(portfolioDocumentRepository.findById(incomingId.toString())).thenReturn(Optional.empty());
        when(portfolioDocumentRepository.findByOwnerAndBrokerType("user-1", BrokerType.GROWW))
                .thenReturn(List.of(primary));
        when(portfolioDocumentRepository.findByOwnerAndBrokerType("user-1", BrokerType.GROW))
                .thenReturn(List.of());
        stubMapperRoundTrip();

        portfolioService.updateTradePortfolio(incoming);

        ArgumentCaptor<PortfolioDocument> captor = ArgumentCaptor.forClass(PortfolioDocument.class);
        verify(portfolioDocumentRepository).save(captor.capture());
        assertNotEquals(primary.getId(), captor.getValue().getId());
        assertEquals("fm-1", captor.getValue().getFamilyMemberId());
    }

    @Test
    void updateTradePortfolio_casDematDifferentBoid_sameName_staysSeparate() {
        UUID incomingId = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
        PortfolioModelV1 incoming = tradeBook(incomingId, "Mirae", BrokerType.CAS_DEMAT, null, "boid-2");

        when(portfolioDocumentRepository.findById(incomingId.toString())).thenReturn(Optional.empty());
        when(portfolioDocumentRepository.findByOwnerAndBrokerTypeAndDematBoid(
                "user-1", BrokerType.CAS_DEMAT, "boid-2"))
                .thenReturn(List.of());
        stubMapperRoundTrip();

        portfolioService.updateTradePortfolio(incoming);

        ArgumentCaptor<PortfolioDocument> captor = ArgumentCaptor.forClass(PortfolioDocument.class);
        verify(portfolioDocumentRepository).save(captor.capture());
        assertEquals(incomingId.toString(), captor.getValue().getId());
        assertEquals("boid-2", captor.getValue().getDematBoid());
        assertEquals("Mirae", captor.getValue().getName());
    }

    @Test
    void updateTradePortfolio_emptyClosedImportCreatesHiddenHistoryMarker() {
        UUID id = UUID.fromString("ffffffff-eeee-dddd-cccc-bbbbbbbbbbbb");
        PortfolioModelV1 incoming = emptyTradeBook(id);
        when(portfolioDocumentRepository.findById(id.toString())).thenReturn(Optional.empty());
        when(portfolioDocumentRepository.findByOwnerAndBrokerType("user-1", BrokerType.ZERODHA))
                .thenReturn(List.of());

        stubMapperRoundTrip();
        portfolioService.updateTradePortfolio(incoming);

        ArgumentCaptor<PortfolioDocument> captor = ArgumentCaptor.forClass(PortfolioDocument.class);
        verify(portfolioDocumentRepository).save(captor.capture());
        assertEquals(PortfolioKind.DELETED, captor.getValue().getPortfolioKind());
        assertEquals(true, captor.getValue().getClosedTradeImport());
    }

    @Test
    void updateTradePortfolio_emptyClosedImportHidesExistingEmptyBrokerShell() {
        UUID id = UUID.fromString("ffffffff-eeee-dddd-cccc-bbbbbbbbbbbb");
        PortfolioDocument existing = brokerDoc(id.toString(), "Zerodha", BrokerType.ZERODHA, null, null);
        when(portfolioDocumentRepository.findById(id.toString())).thenReturn(Optional.of(existing));
        stubMapperRoundTrip();

        portfolioService.updateTradePortfolio(emptyTradeBook(id));

        ArgumentCaptor<PortfolioDocument> captor = ArgumentCaptor.forClass(PortfolioDocument.class);
        verify(portfolioDocumentRepository).save(captor.capture());
        assertEquals(PortfolioKind.DELETED, captor.getValue().getPortfolioKind());
        assertEquals(true, captor.getValue().getClosedTradeImport());
        assertEquals(0.0, captor.getValue().getTotalValue());
    }

    @Test
    void updateTradePortfolio_openSnapshotReactivatesPreviouslyHiddenBrokerBook() {
        UUID id = UUID.fromString("ffffffff-eeee-dddd-cccc-bbbbbbbbbbbb");
        PortfolioDocument hidden = brokerDoc(id.toString(), "Zerodha", BrokerType.ZERODHA, null, null);
        hidden.setPortfolioKind(PortfolioKind.DELETED);
        hidden.setClosedTradeImport(true);
        when(portfolioDocumentRepository.findById(id.toString())).thenReturn(Optional.of(hidden));
        stubMapperRoundTrip();

        portfolioService.updateTradePortfolio(tradeBook(id, "Zerodha", BrokerType.ZERODHA, null, null));

        ArgumentCaptor<PortfolioDocument> captor = ArgumentCaptor.forClass(PortfolioDocument.class);
        verify(portfolioDocumentRepository).save(captor.capture());
        assertEquals(PortfolioKind.BROKER, captor.getValue().getPortfolioKind());
        assertEquals(false, captor.getValue().getClosedTradeImport());
        assertEquals(com.am.common.amcommondata.model.enums.DocumentStatus.ACTIVE,
                captor.getValue().getStatus());
    }

    @Test
    void closedOnlyMarkerStopsSuppressingDemoAfterOwnerScopedDelete() {
        UUID id = UUID.randomUUID();
        PortfolioDocument marker = brokerDoc(id.toString(), "Zerodha", BrokerType.ZERODHA, null, null);
        marker.setPortfolioKind(PortfolioKind.DELETED);
        marker.setClosedTradeImport(true);
        when(portfolioDocumentRepository.existsByOwnerAndClosedTradeImportTrue("user-1"))
                .thenReturn(true, false);
        when(portfolioDocumentRepository.findByOwner("user-1")).thenReturn(List.of(marker));
        when(portfolioMapper.toPublicId(id.toString())).thenReturn(id);

        assertEquals(true, portfolioService.hasClosedTradeImport("user-1"));
        assertEquals(true, portfolioService.deleteByOwnerAndPublicId("user-1", id));
        verify(portfolioDocumentRepository).delete(marker);
        assertEquals(false, portfolioService.hasClosedTradeImport("user-1"));
    }

    private void stubMapperRoundTrip() {
        when(portfolioMapper.toDocument(any(PortfolioModelV1.class))).thenAnswer(inv -> {
            PortfolioModelV1 model = inv.getArgument(0);
            return PortfolioDocument.builder()
                    .id(model.getId() != null ? model.getId().toString() : UUID.randomUUID().toString())
                    .name(model.getName())
                    .owner(model.getOwner())
                    .brokerType(model.getBrokerType())
                    .portfolioKind(PortfolioKind.orBroker(model.getPortfolioKind()))
                    .familyMemberId(model.getFamilyMemberId())
                    .dematBoid(model.getDematBoid())
                    .equities(model.getEquityModels() != null
                            ? model.getEquityModels().stream()
                                    .<EquityDocument>map(e -> EquityDocument.builder()
                                            .symbol(e.getSymbol())
                                            .isin(e.getIsin())
                                            .quantity(e.getQuantity())
                                            .avgBuyingPrice(e.getAvgBuyingPrice())
                                            .currentPrice(e.getCurrentPrice())
                                            .currentValue(e.getCurrentValue())
                                            .build())
                                    .collect(java.util.stream.Collectors.toList())
                            : null)
                    .audit(AuditMetadata.builder()
                            .createdAt(LocalDateTime.now())
                            .updatedAt(LocalDateTime.now())
                            .createdBy(model.getOwner())
                            .build())
                    .build();
        });
        when(portfolioDocumentRepository.save(any(PortfolioDocument.class))).thenAnswer(inv -> inv.getArgument(0));
        when(portfolioMapper.toModel(any(PortfolioDocument.class))).thenAnswer(inv -> {
            PortfolioDocument doc = inv.getArgument(0);
            PortfolioModelV1 model = new PortfolioModelV1();
            model.setId(UUID.fromString(doc.getId()));
            model.setName(doc.getName());
            model.setOwner(doc.getOwner());
            model.setBrokerType(doc.getBrokerType());
            model.setPortfolioKind(doc.getPortfolioKind());
            model.setFamilyMemberId(doc.getFamilyMemberId());
            model.setDematBoid(doc.getDematBoid());
            return model;
        });
    }

    private static PortfolioModelV1 tradeBook(
            UUID id, String name, BrokerType brokerType, String familyMemberId, String dematBoid) {
        PortfolioModelV1 model = new PortfolioModelV1();
        model.setId(id);
        model.setName(name);
        model.setOwner("user-1");
        model.setBrokerType(brokerType);
        model.setPortfolioKind(PortfolioKind.BROKER);
        model.setFamilyMemberId(familyMemberId);
        model.setDematBoid(dematBoid);
        model.setLastTradeAction("REPLACE_ALL");
        model.setEquityModels(new ArrayList<>(List.of(EquityModel.builder()
                .symbol("TCS")
                .isin("INE467B01029")
                .quantity(1.0)
                .avgBuyingPrice(100.0)
                .currentPrice(120.0)
                .currentValue(120.0)
                .build())));
        return model;
    }

    private static PortfolioModelV1 emptyTradeBook(UUID id) {
        PortfolioModelV1 model = new PortfolioModelV1();
        model.setId(id);
        model.setName("Zerodha");
        model.setOwner("user-1");
        model.setBrokerType(BrokerType.ZERODHA);
        model.setPortfolioKind(PortfolioKind.BROKER);
        model.setLastTradeAction("REPLACE_ALL");
        model.setEquityModels(new ArrayList<>());
        return model;
    }

    private static PortfolioDocument brokerDoc(
            String id, String name, BrokerType brokerType, String familyMemberId, String dematBoid) {
        return PortfolioDocument.builder()
                .id(id)
                .name(name)
                .owner("user-1")
                .brokerType(brokerType)
                .portfolioKind(PortfolioKind.BROKER)
                .familyMemberId(familyMemberId)
                .dematBoid(dematBoid)
                .equities(new ArrayList<>())
                .audit(AuditMetadata.builder()
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .createdBy("user-1")
                        .build())
                .build();
    }
}
