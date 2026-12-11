package am.trade.services.service.impl;

import am.trade.persistence.entity.TradeDetailsEntity;
import am.trade.persistence.mapper.TradeDetailsMapper;
import am.trade.persistence.repository.TradeDetailsRepository;
import com.mongodb.client.result.DeleteResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TradeDetailsServiceImplSupersededImportTests {
    @Test
    void reimportCleanupMatchesLegacyCyclesByExecutionOrOrderIdentity() {
        TradeDetailsRepository repository = mock(TradeDetailsRepository.class);
        TradeDetailsMapper mapper = mock(TradeDetailsMapper.class);
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        when(mongoTemplate.remove(any(Query.class), eq(TradeDetailsEntity.class)))
                .thenReturn(DeleteResult.acknowledged(2));
        TradeDetailsServiceImpl service = new TradeDetailsServiceImpl(repository, mapper, mongoTemplate);

        service.deleteSupersededImportedCycles("portfolio-id", "owner-id",
                java.util.List.of("execution-1"), java.util.List.of("order-1"),
                java.util.List.of("replacement-cycle"));

        var queryCaptor = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate).remove(queryCaptor.capture(), eq(TradeDetailsEntity.class));
        Document query = queryCaptor.getValue().getQueryObject();
        assertEquals("owner-id", query.getString("userId"));
        assertEquals("portfolio-id", query.getString("portfolioId"));
        assertEquals("owner-id", query.getString("userId"));
        assertEquals("portfolio-id", query.getString("portfolioId"));
        assertTrue(query.toJson().contains("replacement-cycle"));
        assertTrue(query.toJson().contains("execution-1"));
        assertTrue(query.toJson().contains("order-1"));
    }
}
