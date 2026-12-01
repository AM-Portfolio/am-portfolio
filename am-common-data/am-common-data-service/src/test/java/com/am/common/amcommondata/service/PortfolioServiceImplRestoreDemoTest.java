package com.am.common.amcommondata.service;

import com.am.common.amcommondata.document.portfolio.PortfolioDocument;
import com.am.common.amcommondata.mapper.PortfolioMapper;
import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.enums.BrokerType;
import com.am.common.amcommondata.model.enums.PortfolioKind;
import com.am.common.amcommondata.repository.ledger.AllocationLedgerRepository;
import com.am.common.amcommondata.repository.portfolio.PortfolioDocumentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioServiceImplRestoreDemoTest {

    private static final String OWNER = "user-1";
    private static final String ID = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";

    @Mock private PortfolioDocumentRepository portfolioDocumentRepository;
    @Mock private PortfolioMapper portfolioMapper;
    @Mock private AllocationLedgerRepository allocationLedgerRepository;
    @InjectMocks private PortfolioServiceImpl portfolioService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(portfolioService, "demoTemplatePortfolioId",
                "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    }

    @Test
    void restoreSoftDeletedAsDemo_refusesNonDeletedBroker() {
        PortfolioDocument broker = PortfolioDocument.builder()
                .id(ID)
                .owner(OWNER)
                .name("Zerodha")
                .brokerType(BrokerType.ZERODHA)
                .portfolioKind(PortfolioKind.BROKER)
                .build();
        when(portfolioDocumentRepository.findById(ID)).thenReturn(Optional.of(broker));

        PortfolioModelV1 template = PortfolioModelV1.builder()
                .id(UUID.randomUUID())
                .totalValue(99.0)
                .build();

        assertNull(portfolioService.restoreSoftDeletedAsDemo(ID, OWNER, template));
        verify(portfolioDocumentRepository, never()).save(any());
    }

    @Test
    void restoreSoftDeletedAsDemo_restoresDeletedToDemo() {
        PortfolioDocument deleted = PortfolioDocument.builder()
                .id(ID)
                .owner(OWNER)
                .name("Demo Portfolio")
                .portfolioKind(PortfolioKind.DELETED)
                .build();
        when(portfolioDocumentRepository.findById(ID)).thenReturn(Optional.of(deleted));
        when(portfolioDocumentRepository.save(any(PortfolioDocument.class))).thenAnswer(inv -> inv.getArgument(0));
        when(portfolioMapper.toModel(any(PortfolioDocument.class))).thenAnswer(inv -> {
            PortfolioDocument doc = inv.getArgument(0);
            PortfolioModelV1 model = new PortfolioModelV1();
            model.setId(UUID.fromString(doc.getId()));
            model.setOwner(doc.getOwner());
            model.setName(doc.getName());
            model.setPortfolioKind(doc.getPortfolioKind());
            model.setTotalValue(doc.getTotalValue());
            return model;
        });
        when(portfolioMapper.toDocument(any(PortfolioModelV1.class))).thenAnswer(inv -> {
            PortfolioModelV1 model = inv.getArgument(0);
            return PortfolioDocument.builder()
                    .id(model.getId() != null ? model.getId().toString() : null)
                    .totalValue(model.getTotalValue())
                    .build();
        });

        PortfolioModelV1 template = PortfolioModelV1.builder()
                .id(UUID.randomUUID())
                .totalValue(42.0)
                .build();

        PortfolioModelV1 restored = portfolioService.restoreSoftDeletedAsDemo(ID, OWNER, template);

        assertNotNull(restored);
        assertEquals(PortfolioKind.DEMO, restored.getPortfolioKind());
        assertEquals("Demo Portfolio", restored.getName());
        assertEquals(42.0, restored.getTotalValue());
        verify(portfolioDocumentRepository).save(any(PortfolioDocument.class));
    }

    @Test
    void restoreSoftDeletedAsDemo_refusesOwnerMismatch() {
        PortfolioDocument deleted = PortfolioDocument.builder()
                .id(ID)
                .owner("other-user")
                .portfolioKind(PortfolioKind.DELETED)
                .build();
        when(portfolioDocumentRepository.findById(ID)).thenReturn(Optional.of(deleted));

        assertNull(portfolioService.restoreSoftDeletedAsDemo(ID, OWNER, null));
        verify(portfolioDocumentRepository, never()).save(any());
    }
}
