package am.trade.api.service.impl;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.am.security.context.UserContext;
import am.trade.api.client.AmPortfolioDeleteClient;
import am.trade.api.dto.PortfolioCreateRequest;
import am.trade.api.dto.PortfolioUpdateRequest;
import am.trade.api.service.PortfolioApiService;
import am.trade.api.service.TradeApiService;
import am.trade.common.models.PortfolioMetrics;
import am.trade.common.models.PortfolioModel;
import am.trade.common.models.TradeDetails;
import am.trade.exceptions.TradeException;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.cache.TradeReadSnapshotCache;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.cache.CacheManager;

@Service
@RequiredArgsConstructor
@Slf4j
public class PortfolioApiServiceImpl implements PortfolioApiService {

    private static final ThreadPoolExecutor REMOTE_DELETE_EXECUTOR = new ThreadPoolExecutor(
            2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(200),
            r -> { Thread t = new Thread(r, "portfolio-remote-delete"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.AbortPolicy());

    private final PortfolioPersistenceService portfolioPersistenceService;
    private final TradeApiService tradeApiService;
    private final TradeDetailsService tradeDetailsService;
    private final AmPortfolioDeleteClient amPortfolioDeleteClient;
    private final CacheManager cacheManager;

    @Override
    @Transactional
    @org.springframework.cache.annotation.CacheEvict(value = {"portfolioSummary", "tradeSummaryCache"}, allEntries = true)
    public PortfolioModel createPortfolio(PortfolioCreateRequest request) {
        String userId = UserContext.getUserIdOrThrow();
        log.info("Creating new portfolio for user: {}", userId);

        String kind = request.getKind() != null ? request.getKind() : "BROKER";
        if ("PAPER".equalsIgnoreCase(kind)) {
            java.util.Optional<am.trade.persistence.entity.PortfolioEntity> existingPaper =
                    portfolioPersistenceService.findPaperByOwner(userId);
            if (existingPaper.isPresent()) {
                return portfolioPersistenceService.findByPortfolioId(existingPaper.get().getPortfolioId()).orElseThrow();
            }
        }

        PortfolioModel portfolioModel = PortfolioModel.builder()
                .portfolioId(UUID.randomUUID().toString())
                .name(request.getName())
                .description(request.getDescription())
                .ownerId(userId)
                .active(true)
                .currency(request.getCurrency())
                .initialCapital(request.getInitialCapital())
                .currentCapital(request.getInitialCapital()) // Initially same as initial
                .kind(kind)
                .createdDate(LocalDateTime.now())
                .lastUpdatedDate(LocalDateTime.now())
                .metrics(new PortfolioMetrics())
                .tradeIds(new ArrayList<>())
                .winningTradeIds(new ArrayList<>())
                .losingTradeIds(new ArrayList<>())
                .assetAllocations(new ArrayList<>())
                .build();

        PortfolioModel saved = portfolioPersistenceService.savePortfolio(portfolioModel);
        tradeApiService.publishBulkPortfolioSyncEvent(saved.getPortfolioId(), saved.getName(), saved.getOwnerId(), new ArrayList<>(), "CREATE");
        return saved;
    }

    @Override
    @Transactional
    @org.springframework.cache.annotation.CacheEvict(value = {"portfolioSummary", "tradeSummaryCache"}, allEntries = true)
    public PortfolioModel updatePortfolio(String portfolioId, PortfolioUpdateRequest request) {
        String userId = UserContext.getUserIdOrThrow();
        log.info("Updating portfolio: {} for user: {}", portfolioId, userId);

        java.util.Optional<PortfolioModel> existingPortfolioOpt = portfolioPersistenceService.findByPortfolioId(portfolioId);

        if (existingPortfolioOpt.isEmpty()) {
            log.warn("Portfolio {} not found in local trade DB. Creating a stub and forwarding update.", portfolioId);
            PortfolioModel stubPortfolio = PortfolioModel.builder()
                    .portfolioId(portfolioId)
                    .name(request.getName())
                    .description(request.getDescription())
                    .ownerId(userId)
                    .active(true)
                    .currency(request.getCurrency())
                    .initialCapital(request.getInitialCapital())
                    .currentCapital(request.getInitialCapital())
                    .createdDate(LocalDateTime.now())
                    .lastUpdatedDate(LocalDateTime.now())
                    .metrics(new PortfolioMetrics())
                    .tradeIds(new ArrayList<>())
                    .winningTradeIds(new ArrayList<>())
                    .losingTradeIds(new ArrayList<>())
                    .assetAllocations(new ArrayList<>())
                    .build();
            PortfolioModel saved = portfolioPersistenceService.savePortfolio(stubPortfolio);
            tradeApiService.publishBulkPortfolioSyncEvent(saved.getPortfolioId(), saved.getName(), saved.getOwnerId(), new ArrayList<>(), "REPLACE_ALL");
            return saved;
        }

        PortfolioModel existingPortfolio = existingPortfolioOpt.get();

        if (!existingPortfolio.getOwnerId().equals(userId)) {
            log.error("User {} attempted to update portfolio {} owned by {}", userId, portfolioId, existingPortfolio.getOwnerId());
            throw new IllegalArgumentException("You are not authorized to update this portfolio");
        }

        // Update only user-editable fields
        existingPortfolio.setName(request.getName());
        existingPortfolio.setDescription(request.getDescription());
        existingPortfolio.setCurrency(request.getCurrency());
        existingPortfolio.setInitialCapital(request.getInitialCapital());
        existingPortfolio.setLastUpdatedDate(LocalDateTime.now());
        
        // Save and return
        PortfolioModel saved = portfolioPersistenceService.savePortfolio(existingPortfolio);
        List<TradeDetails> trades = tradeDetailsService.findModelsByPortfolioId(saved.getPortfolioId());
        tradeApiService.publishBulkPortfolioSyncEvent(saved.getPortfolioId(), saved.getName(), saved.getOwnerId(), trades, "REPLACE_ALL");
        return saved;
    }

    @Override
    @Transactional
    @org.springframework.cache.annotation.Caching(evict = {
            @org.springframework.cache.annotation.CacheEvict(value = "portfolioSummary",
                    key = "T(com.am.security.context.UserContext).getUserIdOrThrow()"),
            @org.springframework.cache.annotation.CacheEvict(value = "tradeSummaryCache", allEntries = true)
    })
    public void deletePortfolio(String portfolioId, boolean deleteTrades) {
        String userId = UserContext.getUserIdOrThrow();
        log.info("Deleting portfolio: {} for user: {}. deleteTrades: {}", portfolioId, userId, deleteTrades);
        boolean brokerId = isBrokerPortfolioId(portfolioId);

        java.util.Optional<PortfolioModel> existingPortfolioOpt = portfolioPersistenceService.findByPortfolioId(portfolioId);

        if (existingPortfolioOpt.isEmpty()) {
            if (!brokerId) {
                throw new TradeException("Portfolio not found", HttpStatus.NOT_FOUND);
            }
            log.warn("Portfolio {} not found in local trade DB. Sync-deleting on am-portfolio (not Kafka-only).",
                    portfolioId);
            // Portfolio-only book: am-portfolio is the only source of truth. Failure must not
            // return 204 (ghost remains). Map transport/config errors to a clean 503 body —
            // do not swallow like the local-present path below (local delete already succeeded).
            try {
                timeDeleteStage("remote_delete", () -> amPortfolioDeleteClient.deleteBrokerPortfolio(portfolioId, userId));
                TradeReadSnapshotCache.invalidateUser(cacheManager, userId);
            } catch (IllegalStateException e) {
                log.error("am-portfolio sync-delete failed for portfolio-only book portfolioId={}: {}",
                        portfolioId, e.getMessage());
                throw new TradeException(
                        "Unable to delete portfolio on am-portfolio: " + e.getMessage(),
                        e,
                        HttpStatus.SERVICE_UNAVAILABLE);
            }
            try {
                timeDeleteStage("kafka_publish", () -> tradeApiService.publishBulkPortfolioSyncEvent(
                        portfolioId, portfolioId, userId, new ArrayList<>(), "DELETE_PORTFOLIO"));
            } catch (Exception e) {
                log.warn("Backup DELETE_PORTFOLIO Kafka dispatch failed after sync delete portfolioId={}: {}",
                        portfolioId, e.getMessage());
            }
            return;
        }

        PortfolioModel existingPortfolio = existingPortfolioOpt.get();

        if (!existingPortfolio.getOwnerId().equals(userId)) {
            log.error("User {} attempted to delete portfolio {} owned by {}", userId, portfolioId, existingPortfolio.getOwnerId());
            throw new IllegalArgumentException("You are not authorized to delete this portfolio");
        }

        if (!brokerId) {
            String name = existingPortfolio.getName();
            deleteLegacyPortfolioCopy(name == null || name.isBlank() ? portfolioId : name, userId);
        }
        removeOwnedTrades(portfolioId, userId, deleteTrades);
        if (brokerId) {
            timeDeleteStage("kafka_publish", () -> tradeApiService.publishBulkPortfolioSyncEvent(
                    portfolioId, existingPortfolio.getName(), userId, List.of(), "DELETE_PORTFOLIO"));
        }

        timeDeleteStage("local_portfolio_delete", () -> portfolioPersistenceService.deleteByPortfolioId(portfolioId));
        TradeReadSnapshotCache.invalidateUser(cacheManager, userId);
        log.info("Successfully deleted portfolio: {}", portfolioId);

        if (!brokerId) {
            return;
        }

        // Dual-DB: also sync-delete am-portfolio so broker books cannot remain as ghosts
        // when Kafka fan-out is slow/missed. 404 is treated as success by the client.
        try {
            REMOTE_DELETE_EXECUTOR.execute(() -> {
                try {
                    timeDeleteStage("remote_delete", () -> amPortfolioDeleteClient.deleteBrokerPortfolio(portfolioId, userId));
                } catch (Exception e) {
                    log.warn("am-portfolio async delete sync failed portfolioId={}: {}", portfolioId, e.getMessage());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("Remote portfolio delete queue full; Kafka sync remains available portfolioId={}", portfolioId);
        }
    }

    @Override
    @Transactional
    public void deleteTradeRecords(String portfolioId, boolean deleteTrades) {
        String userId = UserContext.getUserIdOrThrow();
        var portfolio = portfolioPersistenceService.findByPortfolioId(portfolioId);
        if (portfolio.isPresent() && !userId.equals(portfolio.get().getOwnerId())) {
            throw new TradeException("You are not authorized to delete this portfolio", HttpStatus.FORBIDDEN);
        }
        // Portfolio was handled separately. A Kafka delete can arrive first, so
        // finish the requested action for this owner's trades even without a local book.
        removeOwnedTrades(portfolioId, userId, deleteTrades);
        if (portfolio.isPresent()) {
            timeDeleteStage("local_portfolio_delete", () -> portfolioPersistenceService.deleteByPortfolioId(portfolioId));
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictDeleteCaches(userId);
                }
            });
        } else {
            evictDeleteCaches(userId);
        }
    }

    private void removeOwnedTrades(String portfolioId, String userId, boolean deleteTrades) {
        if (deleteTrades) {
            timeDeleteStage("local_trade_delete", () ->
                    tradeDetailsService.deleteOwnedPortfolioTrades(portfolioId, userId));
        } else {
            timeDeleteStage("local_trade_unassign", () ->
                    tradeDetailsService.unassignPortfolioTrades(portfolioId, userId));
        }
    }

    private void evictDeleteCaches(String userId) {
        TradeReadSnapshotCache.invalidateUser(cacheManager, userId);
        try {
            var cache = cacheManager.getCache("portfolioSummary");
            if (cache != null) cache.evictIfPresent(userId);
        } catch (RuntimeException e) {
            log.warn("Trade portfolio list cache eviction failed after deletion", e);
        }
    }

    private void deleteLegacyPortfolioCopy(String name, String userId) {
        try {
            timeDeleteStage("remote_legacy_delete", () -> {
                if (!amPortfolioDeleteClient.deleteLegacyPortfolio(name, userId)) {
                    throw new IllegalStateException("Portfolio service did not confirm deletion");
                }
            });
        } catch (IllegalStateException e) {
            throw new TradeException("Unable to confirm deletion on Portfolio", e, HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private static boolean isBrokerPortfolioId(String portfolioId) {
        try {
            return UUID.fromString(portfolioId).toString().equalsIgnoreCase(portfolioId);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void timeDeleteStage(String stage, Runnable operation) {
        long start = System.nanoTime();
        try {
            operation.run();
        } finally {
            log.info("Portfolio deletion stage={} durationMs={}", stage,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }
}
