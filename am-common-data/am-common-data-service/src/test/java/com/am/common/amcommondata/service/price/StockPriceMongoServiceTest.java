package com.am.common.amcommondata.service.price;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import com.am.common.amcommondata.document.price.StockPriceDocument;
import com.am.common.amcommondata.repository.price.StockPriceMongoRepository;

@ExtendWith(MockitoExtension.class)
class StockPriceMongoServiceTest {

    @Mock private StockPriceMongoRepository repository;
    @Mock private MongoTemplate mongoTemplate;
    @Mock private BulkOperations bulkOps;

    private StockPriceMongoService service;

    @BeforeEach
    void setUp() {
        when(mongoTemplate.bulkOps(any(BulkOperations.BulkMode.class), any(Class.class))).thenReturn(bulkOps);
        service = new StockPriceMongoService(repository, mongoTemplate);
    }

    private Document savedSet(StockPriceDocument doc) {
        service.saveAll(List.of(doc));
        ArgumentCaptor<Update> captor = ArgumentCaptor.forClass(Update.class);
        verify(bulkOps).upsert(any(Query.class), captor.capture());
        return (Document) captor.getValue().getUpdateObject().get("$set");
    }

    @Test
    void previousClosePresent_isWrittenWithItsDate() {
        Document set = savedSet(StockPriceDocument.builder().symbol("TCS").lastPrice(2480.5)
                .previousClose(2472.1).previousCloseDate("2026-12-01").build());

        assertEquals(2472.1, set.get("previousClose"));
        assertEquals("2026-12-01", set.get("previousCloseDate"));
    }

    @Test
    void previousCloseNull_neverErasesStoredValue() {
        Document set = savedSet(StockPriceDocument.builder().symbol("TCS").lastPrice(2480.5).build());

        assertFalse(set.containsKey("previousClose"));
        assertFalse(set.containsKey("previousCloseDate"));
        assertTrue(set.containsKey("lastPrice"));
    }

    @Test
    void bulkFailure_isPropagatedSoCallersDoNotAckLostData() {
        doThrow(new IllegalStateException("mongo down")).when(bulkOps).execute();

        assertThrows(IllegalStateException.class, () -> service.saveAll(
                List.of(StockPriceDocument.builder().symbol("TCS").lastPrice(1.0).build())));
    }

    @Test
    void transientMongoTimeout_isRetriedAndSucceeds() {
        when(bulkOps.execute())
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("Read timed out"))
                .thenReturn(null);

        service.saveAll(List.of(StockPriceDocument.builder().symbol("TCS").lastPrice(2546.0).build()));

        verify(bulkOps, org.mockito.Mockito.times(2)).execute();
    }
}
