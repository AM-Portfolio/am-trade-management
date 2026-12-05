package am.trade.api.service.impl;

import am.trade.api.dto.DashboardPreferencesRequest;
import am.trade.api.dto.DashboardPreferencesResponse;
import am.trade.common.models.DashboardPreferences;
import am.trade.persistence.repository.DashboardPreferencesRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserPreferencesServiceImplTests {

    @Mock
    private DashboardPreferencesRepository repository;

    @Mock
    private MongoTemplate mongoTemplate;

    @Test
    void getDashboardPreferencesReturnsNewestWithoutMutatingDuplicates() {
        var newest = DashboardPreferences.builder()
                .id("pref-new")
                .userId("u1")
                .defaultMetricTypes(List.of("PERFORMANCE"))
                .updatedAt(LocalDateTime.now())
                .build();
        var stale = DashboardPreferences.builder()
                .id("pref-old")
                .userId("u1")
                .defaultMetricTypes(List.of("RISK"))
                .updatedAt(LocalDateTime.now().minusMinutes(5))
                .build();
        when(repository.findAllByUserIdOrderByUpdatedAtDesc("u1")).thenReturn(List.of(newest, stale));

        var service = new UserPreferencesServiceImpl(repository, mongoTemplate);
        DashboardPreferencesResponse response = service.getDashboardPreferences("u1");

        assertEquals("pref-new", response.getId());
        verify(repository, org.mockito.Mockito.never()).deleteAll(any());
    }

    @Test
    void saveDashboardPreferencesUsesAtomicUpsertAndRetriesOnDuplicateKey() {
        var req = DashboardPreferencesRequest.builder()
                .defaultMetricTypes(List.of("PERFORMANCE", "RISK"))
                .defaultTimeRange("MONTHLY")
                .build();
        var persisted = DashboardPreferences.builder()
                .id("pref-1")
                .userId("u1")
                .defaultMetricTypes(List.of("PERFORMANCE", "RISK"))
                .defaultTimeRange("MONTHLY")
                .build();

        when(repository.findAllByUserIdOrderByUpdatedAtDesc("u1")).thenReturn(List.of());
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(DashboardPreferences.class)))
                .thenThrow(new DuplicateKeyException("dup"))
                .thenReturn(persisted);

        var service = new UserPreferencesServiceImpl(repository, mongoTemplate);
        DashboardPreferencesResponse response = service.saveDashboardPreferences("u1", req);

        assertEquals("pref-1", response.getId());
        verify(mongoTemplate, times(2)).findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(DashboardPreferences.class));
        verify(repository, org.mockito.Mockito.never()).deleteAll(any());
    }

    @Test
    void concurrentSavesForSameUserSerializeCleanly() throws Exception {
        var req = DashboardPreferencesRequest.builder()
                .defaultMetricTypes(List.of("PERFORMANCE"))
                .defaultTimeRange("MONTHLY")
                .build();
        var activeCount = new AtomicInteger(0);
        var maxConcurrent = new AtomicInteger(0);

        when(repository.findAllByUserIdOrderByUpdatedAtDesc("u1")).thenReturn(List.of());
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(DashboardPreferences.class)))
                .thenAnswer(inv -> {
                    int now = activeCount.incrementAndGet();
                    maxConcurrent.accumulateAndGet(now, Math::max);
                    Thread.sleep(10);
                    activeCount.decrementAndGet();
                    return DashboardPreferences.builder().id("pref-1").userId("u1").defaultMetricTypes(List.of("PERFORMANCE")).build();
                });

        var service = new UserPreferencesServiceImpl(repository, mongoTemplate);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        List<Future<DashboardPreferencesResponse>> futures;
        try {
            futures = java.util.stream.IntStream.range(0, 8)
                    .mapToObj(i -> pool.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        return service.saveDashboardPreferences("u1", req);
                    }))
                    .toList();
            start.countDown();
            for (var f : futures) {
                assertNotNull(f.get(5, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, maxConcurrent.get());
    }
}
