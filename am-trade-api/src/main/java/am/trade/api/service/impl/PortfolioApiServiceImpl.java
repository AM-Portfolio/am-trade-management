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
        // A new portfolio only changes this owner's portfolio list. Avoid the old
        // allEntries eviction here: with Redis ACL-safe SCAN it can walk the whole
        // cache and keep the gateway request open until the OMS times out.
        evictPortfolioSummaryForOwner(saved.getOwnerId());
        return saved;
    }

    private void evictPortfolioSummaryForOwner(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) return;
        try {
            var cache = cacheManager.getCache("portfolioSummary");
            if (cache != null) cache.evictIfPresent(ownerId);
        } catch (RuntimeException e) {
            // Cache invalidation is best-effort; creation must remain available when
            // Redis is unavailable or temporarily rejects a command.
            log.warn("Portfolio summary cache eviction failed for owner {}: {}", ownerId, e.getMessage());
        }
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
    public void deletePortfolio(String portfolioId, boolean deleteTrades) {
        String userId = UserContext.getUserIdOrThrow();
        log.info("Deleting portfolio: {} for user: {}. deleteTrades: {}", portfolioId, userId, deleteTrades);
        boolean brokerId = isBrokerPortfolioId(portfolioId);

        java.util.Optional<PortfolioModel> existingPortfolioOpt = portfolioPersistenceService.findByPortfolioId(portfolioId);

        if (existingPortfolioOpt.isEmpty()) {
            if (!brokerId) {
                // Legacy Trade books use their display name as the identifier. A
                // first delete can remove the local Trade row while an old or
                // duplicate am-portfolio broker document is still visible. Allow
                // the retry to publish the same owner-scoped delete so the
                // portfolio consumer can remove every matching legacy row.
                log.warn("Legacy portfolio {} is absent from local Trade DB; retrying owner-scoped delete", portfolioId);
                removeOwnedTrades(portfolioId, userId, deleteTrades);
                try {
                    timeDeleteStage("kafka_publish", () -> tradeApiService.publishBulkPortfolioSyncEvent(
                            portfolioId, portfolioId, userId, new ArrayList<>(), "DELETE_PORTFOLIO"));
                    evictDeleteCachesAfterCommit(userId);
                } catch (Exception e) {
                    log.error("Failed to publish legacy portfolio delete portfolioId={}: {}",
                            portfolioId, e.getMessage(), e);
                    throw new TradeException("Unable to queue portfolio deletion", e,
                            HttpStatus.SERVICE_UNAVAILABLE);
                }
                return;
            }
            log.warn("Portfolio {} not found in local trade DB. Deleting through the portfolio sync event.",
                    portfolioId);
            // Portfolio-only book: am-portfolio owns the record. Queue its owner-scoped
            // DELETE_PORTFOLIO event instead of blocking on an internal HTTP route that may
            // not exist on the currently deployed am-portfolio version.
            // Historical trades can exist without a local PortfolioEntity. The explicit
            // delete/unassign flag still applies to those owner-scoped rows.
            removeOwnedTrades(portfolioId, userId, deleteTrades);
            try {
                timeDeleteStage("kafka_publish", () -> tradeApiService.publishBulkPortfolioSyncEvent(
                        portfolioId, portfolioId, userId, new ArrayList<>(), "DELETE_PORTFOLIO"));
                evictDeleteCachesAfterCommit(userId);
            } catch (Exception e) {
                log.error("Failed to publish portfolio-only delete event portfolioId={}: {}",
                        portfolioId, e.getMessage(), e);
                throw new TradeException("Unable to queue portfolio deletion", e,
                        HttpStatus.SERVICE_UNAVAILABLE);
            }
            return;
        }

        PortfolioModel existingPortfolio = existingPortfolioOpt.get();

        if (!existingPortfolio.getOwnerId().equals(userId)) {
            log.error("User {} attempted to delete portfolio {} owned by {}", userId, portfolioId, existingPortfolio.getOwnerId());
            throw new IllegalArgumentException("You are not authorized to delete this portfolio");
        }

        removeOwnedTrades(portfolioId, userId, deleteTrades);
        if (brokerId) {
            timeDeleteStage("kafka_publish", () -> tradeApiService.publishBulkPortfolioSyncEvent(
                    portfolioId, existingPortfolio.getName(), userId, List.of(), "DELETE_PORTFOLIO"));
        } else {
            // Legacy trade books use a display name as their ID. Do not make the local
            // delete wait for am-portfolio's HTTP service: that dependency used to turn
            // a temporary outage into a failed delete and left the book visible. The
            // existing Kafka consumer deletes the am-portfolio row by owner + name.
            String name = existingPortfolio.getName();
            String legacyName = name == null || name.isBlank() ? portfolioId : name;
            timeDeleteStage("kafka_publish", () -> tradeApiService.publishBulkPortfolioSyncEvent(
                    portfolioId, legacyName, userId, List.of(), "DELETE_PORTFOLIO"));
        }

        timeDeleteStage("local_portfolio_delete", () -> portfolioPersistenceService.deleteByPortfolioId(portfolioId));
        evictDeleteCachesAfterCommit(userId);
        log.info("Successfully deleted portfolio: {}", portfolioId);

        // Dual-DB: broker-ID books are sync-deleted from am-portfolio in the background
        // so transient downstream failures do not block the local delete response.
        // Legacy-name books are removed by the DELETE_PORTFOLIO Kafka event above.
        if (!brokerId) return;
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
        evictDeleteCachesAfterCommit(userId);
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

    private void evictDeleteCachesAfterCommit(String userId) {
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
