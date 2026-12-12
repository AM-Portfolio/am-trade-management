package am.trade.api.service.impl;

import am.trade.common.models.CalendarLatestActivity;
import am.trade.common.models.PortfolioMetrics;
import am.trade.common.models.PortfolioModel;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeSummary;
import am.trade.common.models.market.MarketDataResponse;
import am.trade.models.enums.TradeStatus;
import am.trade.services.cache.TradeReadSnapshotCache;
import am.trade.services.service.PortfolioService;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.impl.TradeProcessingServiceImpl;
import am.trade.api.service.TradeManagementService;
import am.trade.api.service.TradeValuation;
import am.trade.api.client.MarketDataApiClient;
import am.trade.api.client.MutualFundNavClient;
import am.trade.api.client.MutualFundNavMark;
import am.trade.common.models.InstrumentInfo;
import am.trade.common.util.NseMarketCalendar;
import am.trade.common.util.SchemeMfDisplayNames;
import am.trade.common.util.SchemeMfInstrumentClassifier;
import am.trade.common.util.ValidationUtils;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.CacheManager;
import org.springframework.cache.Cache;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import am.trade.common.logger.AppLogger;
import am.trade.persistence.repository.PortfolioRepository;
import am.trade.persistence.entity.PortfolioEntity;
import am.trade.persistence.entity.TradeDetailsEntity;
import am.trade.persistence.mapper.TradeDetailsMapper;
import java.util.Optional;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Implementation of TradeManagementService that provides calendar-based trade
 * analytics
 */

@Service
@RequiredArgsConstructor
public class TradeManagementServiceImpl implements TradeManagementService {

    private static final int DECIMAL_SCALE = 4;
    private static final ZoneId MARKET_ZONE = NseMarketCalendar.MARKET_ZONE;
    private static final int HISTORICAL_CLOSE_CONCURRENCY = 6;
    private static final int SNAPSHOT_REFRESH_CONCURRENCY = 2;
    private final AtomicInteger histThreadSeq = new AtomicInteger(1);
    private final AtomicInteger refreshThreadSeq = new AtomicInteger(1);
    private final Object executorLock = new Object();
    private final Object refreshExecutorLock = new Object();
    private volatile Executor historicalCloseExecutor;
    private volatile ExecutorService fallbackHistoricalExecutor;
    private volatile ExecutorService snapshotRefreshExecutor;
    private final ExecutorService snapshotLookupExecutor = new ThreadPoolExecutor(
            0, 16, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "trade-snapshot-lookup");
                thread.setDaemon(true);
                return thread;
            });
    private Clock clock = Clock.systemUTC();

    @Value("${am.trade.market-data.nse-holidays:}")
    private String nseHolidaysCsv = "";

    @Value("${am.trade.read-snapshot.swr-enabled:true}")
    private boolean swrEnabled = true;

    @Value("${am.trade.read-snapshot.lookup-budget-ms:0}")
    private long snapshotLookupBudgetMs;

    @Value("${am.trade.read-snapshot.async-writes:false}")
    private boolean asyncSnapshotWrites;

    @Autowired(required = false)
    @Qualifier("tradeHistoricalCloseExecutor")
    public void setHistoricalCloseExecutor(Executor historicalCloseExecutor) {
        this.historicalCloseExecutor = historicalCloseExecutor;
    }

    void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    void setNseHolidaysCsv(String nseHolidaysCsv) {
        this.nseHolidaysCsv = nseHolidaysCsv != null ? nseHolidaysCsv : "";
    }

    LocalDate resolvePreviousTradingDate(LocalDate today) {
        return NseMarketCalendar.previousTradingDay(today, NseMarketCalendar.parseHolidays(nseHolidaysCsv));
    }

    private Executor getHistoricalCloseExecutor() {
        Executor configured = this.historicalCloseExecutor;
        if (configured != null) {
            return configured;
        }
        ExecutorService existing = this.fallbackHistoricalExecutor;
        if (existing != null && !existing.isShutdown()) {
            return existing;
        }
        synchronized (executorLock) {
            if (fallbackHistoricalExecutor == null || fallbackHistoricalExecutor.isShutdown()) {
                fallbackHistoricalExecutor = Executors.newFixedThreadPool(
                        HISTORICAL_CLOSE_CONCURRENCY,
                        r -> {
                            Thread t = new Thread(r, "trade-hist-close-" + histThreadSeq.getAndIncrement());
                            t.setDaemon(true);
                            return t;
                        });
            }
            return fallbackHistoricalExecutor;
        }
    }

    @PreDestroy
    void shutdownFallbackExecutor() {
        snapshotLookupExecutor.shutdownNow();
        ExecutorService pool = this.fallbackHistoricalExecutor;
        if (pool != null) {
            pool.shutdown();
        }
        ExecutorService refreshPool = this.snapshotRefreshExecutor;
        if (refreshPool != null) {
            refreshPool.shutdown();
        }
    }

    private ExecutorService getSnapshotRefreshExecutor() {
        ExecutorService existing = this.snapshotRefreshExecutor;
        if (existing != null && !existing.isShutdown()) {
            return existing;
        }
        synchronized (refreshExecutorLock) {
            if (snapshotRefreshExecutor == null || snapshotRefreshExecutor.isShutdown()) {
                snapshotRefreshExecutor = new java.util.concurrent.ThreadPoolExecutor(
                        SNAPSHOT_REFRESH_CONCURRENCY, SNAPSHOT_REFRESH_CONCURRENCY,
                        0L, TimeUnit.MILLISECONDS,
                        new java.util.concurrent.ArrayBlockingQueue<>(32),
                        r -> {
                            Thread t = new Thread(r, "trade-snapshot-refresh-" + refreshThreadSeq.getAndIncrement());
                            t.setDaemon(true);
                            return t;
                        },
                        new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
            }
            return snapshotRefreshExecutor;
        }
    }

    private record EquityPrice(TradeDetails trade, String symbol, BigDecimal currentPrice,
                               Double previousClose, LocalDate importDate, boolean absurdEntry,
                               Instant quoteTimestamp, boolean priceStale) {}

    private record QuoteFreshness(Instant quoteTimestamp, boolean priceStale) {}

    private static BigDecimal resolveEntryUnitCost(TradeDetails trade, BigDecimal quantity) {
        var entry = trade.getEntryInfo();
        if (entry == null) {
            return null;
        }
        BigDecimal price = entry.getPrice();
        if (price != null && price.signum() > 0) {
            return price;
        }
        BigDecimal total = entry.getTotalValue();
        if (total == null || total.signum() <= 0 || quantity.signum() <= 0) {
            return null;
        }
        return total.divide(quantity, java.math.MathContext.DECIMAL128);
    }
    private static final RoundingMode ROUNDING_MODE = RoundingMode.HALF_UP;
    /**
     * Entry vs LTP ratios beyond this look like scale/statement errors (e.g. BSE ₹36.81 vs ₹3665 ≈ 100×),
     * not ordinary multi-baggers. 10× was too aggressive for long-held winners.
     */
    private static final BigDecimal ABSURD_ENTRY_RATIO_HIGH = new BigDecimal("50");
    private static final BigDecimal ABSURD_ENTRY_RATIO_LOW = new BigDecimal("0.02");

    private final TradeDetailsService tradeDetailsService;
    private final PortfolioRepository portfolioRepository;
    private final PortfolioService portfolioService;
    private final TradeDetailsMapper tradeDetailsMapper;
    private final AppLogger log;
    private final MarketDataApiClient marketDataApiClient;
    private final ValidationUtils validationUtils;
    private final am.trade.services.service.PortfolioSyncInstrumentResolver portfolioSyncInstrumentResolver;
    private final MutualFundNavClient mutualFundNavClient;
    private final CacheManager cacheManager;
    private final ObjectMapper objectMapper;

    private final ConcurrentHashMap<String, CompletableFuture<CachedTradePage>> inFlightHoldings =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Map<String, List<TradeDetails>>>> inFlightCalendars =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Void>> inFlightRefreshes =
            new ConcurrentHashMap<>();

    private record CachedTradePage(List<TradeDetails> content, long totalElements) {}

    private record SnapshotLookup<T>(String key, T value, boolean stale) {}

    private <T> SnapshotLookup<T> lookupSnapshot(String userId, String keyPrefix, String keySuffix,
            Function<String, T> decoder) {
        Supplier<SnapshotLookup<T>> lookup = () -> {
            String version = TradeReadSnapshotCache.versionForUser(cacheManager, userId);
            if (version == null) return null;

            String key = keyPrefix + version + keySuffix;
            String fresh = readSnapshot(TradeReadSnapshotCache.SNAPSHOT_CACHE, key, "fresh");
            T value = fresh == null ? null : decoder.apply(fresh);
            if (value != null || !swrEnabled) return new SnapshotLookup<>(key, value, false);

            String stale = readSnapshot(TradeReadSnapshotCache.STALE_SNAPSHOT_CACHE, key, "stale");
            value = stale == null ? null : decoder.apply(stale);
            return new SnapshotLookup<>(key, value, value != null);
        };
        if (snapshotLookupBudgetMs <= 0) return lookup.get();

        Future<SnapshotLookup<T>> pending;
        try {
            pending = snapshotLookupExecutor.submit(lookup::get);
        } catch (RejectedExecutionException e) {
            log.debug("Trade snapshot lookup workers busy, loading from database");
            return null;
        }
        try {
            return pending.get(snapshotLookupBudgetMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            log.warn("Trade snapshot lookup exceeded {} ms, loading from database", snapshotLookupBudgetMs);
        } catch (ExecutionException e) {
            log.warn("Trade snapshot lookup failed: {}", e.getCause().getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
        return null;
    }

    private String readSnapshot(String cacheName, String key, String label) {
        long startNs = System.nanoTime();
        try {
            Cache cache = cacheManager == null ? null : cacheManager.getCache(cacheName);
            String value = cache == null ? null : cache.get(key, String.class);
            if (value != null || TradeReadSnapshotCache.SNAPSHOT_CACHE.equals(cacheName)) {
                log.info("[tradeReadSnapshot] kind={} tier={} hit={} lookupMs={}",
                        key.startsWith("calendar|") ? "calendar" : "holdings",
                        label,
                        value != null, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
            }
            return value;
        } catch (Exception e) {
            log.warn("Trade read snapshot lookup failed ({}): {}", cacheName, e.getClass().getSimpleName());
            return null;
        }
    }

    private void writeSnapshot(String key, Object value) {
        if (key == null || cacheManager == null) return;
        try {
            String serialized = objectMapper.writeValueAsString(value);
            if (asyncSnapshotWrites) {
                getSnapshotRefreshExecutor().execute(() -> storeSnapshot(key, serialized));
            } else {
                storeSnapshot(key, serialized);
            }
        } catch (Exception e) {
            log.warn("Trade read snapshot write failed: {}", e.getClass().getSimpleName());
        }
    }

    private void storeSnapshot(String key, String serialized) {
        try {
            Cache freshCache = cacheManager.getCache(TradeReadSnapshotCache.SNAPSHOT_CACHE);
            if (freshCache != null) {
                freshCache.put(key, serialized);
            }
            Cache staleCache = cacheManager.getCache(TradeReadSnapshotCache.STALE_SNAPSHOT_CACHE);
            if (staleCache != null) {
                staleCache.put(key, serialized);
            }
        } catch (Exception e) {
            log.warn("Trade read snapshot write failed: {}", e.getClass().getSimpleName());
        }
    }

    private void evictReadSnapshots(String userId) {
        TradeReadSnapshotCache.invalidateUser(cacheManager, userId);
    }

    private static <V> V shareInFlight(
            ConcurrentHashMap<String, CompletableFuture<V>> inFlight, String key, Supplier<V> loader) {
        CompletableFuture<V> pending = new CompletableFuture<>();
        CompletableFuture<V> existing = inFlight.putIfAbsent(key, pending);
        if (existing != null) {
            try {
                return existing.join();
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof RuntimeException cause) throw cause;
                if (failure.getCause() instanceof Error cause) throw cause;
                throw failure;
            }
        }
        try {
            V result = loader.get();
            inFlight.remove(key, pending);
            pending.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            inFlight.remove(key, pending);
            pending.completeExceptionally(failure);
            throw failure;
        }
    }

    private void triggerBackgroundRefresh(String key, String userId, Runnable refreshAction) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String authToken = com.am.security.context.UserContext.getToken();
        CompletableFuture<Void> pending = new CompletableFuture<>();
        if (inFlightRefreshes.putIfAbsent(key, pending) != null) {
            return;
        }
        try {
            getSnapshotRefreshExecutor().execute(() -> {
                com.am.security.context.UserContext.setUserId(userId);
                if (authToken != null && !authToken.isBlank()) {
                    com.am.security.context.UserContext.setToken(authToken);
                }
                try {
                    refreshAction.run();
                    pending.complete(null);
                } catch (Exception e) {
                    log.warn("Background trade snapshot refresh failed: {}", e.getClass().getSimpleName());
                    pending.completeExceptionally(e);
                } finally {
                    inFlightRefreshes.remove(key, pending);
                    com.am.security.context.UserContext.clear();
                }
            });
        } catch (Exception e) {
            inFlightRefreshes.remove(key, pending);
            pending.completeExceptionally(e);
            log.warn("Failed to schedule background trade snapshot refresh: {}", e.getClass().getSimpleName());
        }
    }

    @Override
    public Optional<CalendarLatestActivity> getLatestCalendarActivity(String portfolioId) {
        String userId = com.am.security.context.UserContext.getUserIdOrThrow();
        String scopedPortfolio = StringUtils.hasText(portfolioId) ? portfolioId : null;
        List<String> paperPortfolioIds = scopedPortfolio == null
                ? portfolioRepository.findByOwnerId(userId).stream()
                        .filter(portfolio -> "PAPER".equalsIgnoreCase(portfolio.getKind()))
                        .map(PortfolioEntity::getPortfolioId)
                        .toList()
                : List.of();

        return tradeDetailsService.findLatestEntryTimestamp(userId, scopedPortfolio, paperPortfolioIds)
                .map(LocalDateTime::toLocalDate)
                .map(date -> new CalendarLatestActivity(date, date.getYear(), date.getMonthValue()));
    }

    @Override
    public Map<String, List<TradeDetails>> getTradeDetailsByDay(LocalDate date, String portfolioId) {
        return getTradeDetailsByDay(date, portfolioId, true);
    }

    @Override
    public Map<String, List<TradeDetails>> getTradeDetailsByDay(LocalDate date, String portfolioId, boolean includeLivePrices) {
        return getTradeDetailsByDateRange(date, date, portfolioId, includeLivePrices);
    }

    @Override
    public Map<String, List<TradeDetails>> getTradeDetailsByMonth(int year, int month, String portfolioId) {
        return getTradeDetailsByMonth(year, month, portfolioId, true);
    }

    @Override
    public Map<String, List<TradeDetails>> getTradeDetailsByMonth(int year, int month, String portfolioId, boolean includeLivePrices) {
        LocalDate startDate = LocalDate.of(year, month, 1);
        LocalDate endDate = startDate.plusMonths(1).minusDays(1);

        return getTradeDetailsByDateRange(startDate, endDate, portfolioId, includeLivePrices);
    }

    @Override
    public Map<String, List<TradeDetails>> getTradeDetailsByQuarter(int year, int quarter, String portfolioId) {
        // Calculate the start month of the quarter (1->1, 2->4, 3->7, 4->10)
        int startMonth = (quarter - 1) * 3 + 1;

        LocalDate startDate = LocalDate.of(year, startMonth, 1);
        LocalDate endDate = startDate.plusMonths(3).minusDays(1);

        return getTradeDetailsByDateRange(startDate, endDate, portfolioId);
    }

    @Override
    public Map<String, List<TradeDetails>> getTradeDetailsByFinancialYear(int financialYear, String portfolioId) {
        // Financial year is from April 1 to March 31
        // For FY 2024-2025, financialYear parameter would be 2025
        int startYear = financialYear - 1;

        LocalDate startDate = LocalDate.of(startYear, Month.APRIL, 1);
        LocalDate endDate = LocalDate.of(financialYear, Month.MARCH, 31);

        return getTradeDetailsByDateRange(startDate, endDate, portfolioId);
    }

    @Override
    public Map<String, List<TradeDetails>> getTradeDetailsByDateRange(LocalDate startDate, LocalDate endDate,
            String portfolioId) {
        return getTradeDetailsByDateRange(startDate, endDate, portfolioId, true);
    }

    @Override
    public Map<String, List<TradeDetails>> getTradeDetailsByDateRange(LocalDate startDate, LocalDate endDate,
            String portfolioId, boolean includeLivePrices) {
        LocalDateTime startDateTime = startDate.atStartOfDay();
        LocalDateTime endDateTime = endDate.plusDays(1).atStartOfDay().minusNanos(1);

        return getTradeDetailsByDateTimeRange(startDateTime, endDateTime, portfolioId, includeLivePrices);
    }

    private Map<String, List<TradeDetails>> decodeCalendarSnapshot(String snapshot) {
        try {
            return objectMapper.readValue(snapshot, new TypeReference<Map<String, List<TradeDetails>>>() {});
        } catch (Exception e) {
            log.warn("Trade calendar snapshot decode failed: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    private CachedTradePage decodeHoldingsSnapshot(String snapshot) {
        try {
            return objectMapper.readValue(snapshot, CachedTradePage.class);
        } catch (Exception e) {
            log.warn("Trade holdings snapshot decode failed: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    private Map<String, List<TradeDetails>> getTradeDetailsByDateTimeRange(LocalDateTime startDateTime,
            LocalDateTime endDateTime, String portfolioId, boolean includeLivePrices) {
        String userId = com.am.security.context.UserContext.getUserIdOrThrow();
        log.info("Filtering trades for user {} between {} and {}", userId, startDateTime, endDateTime);
        var snapshot = lookupSnapshot(userId,
                "calendar|" + (includeLivePrices ? "live" : "fast") + "|" + userId + "|",
                "|" + (portfolioId == null ? "" : portfolioId) + "|" + startDateTime + "|" + endDateTime,
                this::decodeCalendarSnapshot);
        if (snapshot == null) {
            return computeAndCacheCalendarRange(userId, null, startDateTime, endDateTime, portfolioId, includeLivePrices);
        }
        String snapshotKey = snapshot.key();
        Supplier<Map<String, List<TradeDetails>>> load = () -> shareInFlight(inFlightCalendars, snapshotKey,
                () -> computeAndCacheCalendarRange(userId, snapshotKey, startDateTime, endDateTime, portfolioId, includeLivePrices));
        if (snapshot.value() != null) {
            if (snapshot.stale()) {
                triggerBackgroundRefresh(snapshotKey, userId, load::get);
            }
            return snapshot.value();
        }
        return load.get();
    }

    private Map<String, List<TradeDetails>> computeAndCacheCalendarRange(
            String userId, String snapshotKey, LocalDateTime startDateTime,
            LocalDateTime endDateTime, String portfolioId, boolean includeLivePrices) {
        List<TradeDetails> trades;
        long dbStartNs = System.nanoTime();
        // If portfolio ID is provided, filter by it
        if (portfolioId != null && !portfolioId.isEmpty()) {
            trades = tradeDetailsService.findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(userId, portfolioId, startDateTime, endDateTime);
            if (trades.isEmpty()) {
                healOrphanedImportedTrades(portfolioId, userId);
                trades = tradeDetailsService.findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(userId, portfolioId, startDateTime, endDateTime);
            }
        } else {
            trades = tradeDetailsService.findModelsByUserIdAndEntryInfoTimestampBetween(userId, startDateTime, endDateTime);
            java.util.Set<String> paperIds = portfolioRepository.findByOwnerId(userId).stream()
                    .filter(p -> "PAPER".equalsIgnoreCase(p.getKind()))
                    .map(PortfolioEntity::getPortfolioId)
                    .collect(Collectors.toSet());
            trades = trades.stream().filter(t -> !paperIds.contains(t.getPortfolioId())).collect(Collectors.toList());
        }

        long dbMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dbStartNs);
        log.info("Retained {} trades after date filtering", trades.size());

        long enrichStartNs = System.nanoTime();
        boolean enriched = includeLivePrices && enrichWithLivePrices(trades);
        log.info("[tradeRead] kind=calendar rows={} dbMs={} enrichMs={} cacheable={}",
                trades.size(), dbMs,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - enrichStartNs), enriched);

        // Group trades by portfolio ID
        Map<String, List<TradeDetails>> result = trades.stream()
                .collect(Collectors.groupingBy(
                        TradeDetails::getPortfolioId,
                        Collectors.toList()));
        // Cache the database result even when one live-price provider is slow
        // or unavailable. The read path must not turn a partial enrichment
        // into a cache miss on every subsequent calendar load.
        if (!result.isEmpty()) writeSnapshot(snapshotKey, result);
        return result;
    }

    @Override
    public List<TradeDetails> getAllTradesByTradePortfolioId(String portfolioId) {
        String userId = com.am.security.context.UserContext.getUserIdOrThrow();
        List<TradeDetails> trades = tradeDetailsService.findModelsByUserIdAndPortfolioId(userId, portfolioId);
        if (trades.isEmpty()) {
            healOrphanedImportedTrades(portfolioId, userId);
            trades = tradeDetailsService.findModelsByUserIdAndPortfolioId(userId, portfolioId);
        }
        enrichWithLivePrices(trades, true);
        return trades;
    }

    @Override
    public Page<TradeDetails> getTradeDetailsByPortfolio(String portfolioId, Pageable pageable) {
        String userId = com.am.security.context.UserContext.getUserIdOrThrow();
        Page<TradeDetails> page = tradeDetailsService.findModelsByUserIdAndPortfolioId(userId, portfolioId, pageable);
        if (page.isEmpty()) {
            healOrphanedImportedTrades(portfolioId, userId);
            page = tradeDetailsService.findModelsByUserIdAndPortfolioId(userId, portfolioId, pageable);
        }
        enrichWithLivePrices(page.getContent());
        return page;
    }

    /**
     * Doc-parser Kafka imports historically saved trades without {@code userId}.
     * Holdings queries filter by userId+portfolioId, so those rows look missing.
     * Only heal when the authenticated user owns the portfolio.
     */
    private boolean healOrphanedImportedTrades(String portfolioId, String userId) {
        Optional<PortfolioEntity> portfolio = portfolioRepository.findByPortfolioId(portfolioId);
        if (portfolio.isEmpty() || !userId.equals(portfolio.get().getOwnerId())) {
            return false;
        }
        long updated = tradeDetailsService.backfillMissingUserId(portfolioId, userId);
        if (updated > 0) {
            evictReadSnapshots(userId);
        }
        return true;
    }

    @Override
    public List<TradeDetails> getTradesByDateRange(String portfolioId, LocalDate startDate, LocalDate endDate) {
        LocalDateTime startDateTime = startDate.atStartOfDay();
        LocalDateTime endDateTime = endDate.plusDays(1).atStartOfDay().minusNanos(1);

        String userId = com.am.security.context.UserContext.getUserIdOrThrow();
        List<TradeDetails> filteredTrades = tradeDetailsService.findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(userId, portfolioId, startDateTime, endDateTime);
        if (filteredTrades.isEmpty()) {
            healOrphanedImportedTrades(portfolioId, userId);
            filteredTrades = tradeDetailsService.findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(userId, portfolioId, startDateTime, endDateTime);
        }
                
        enrichWithLivePrices(filteredTrades);
        return filteredTrades;
    }

    @Override
    public List<TradeDetails> getTradesBySymbols(String portfolioId, List<String> symbols) {
        log.info("Fetching trades for portfolio: {} filtered by symbols: {}", portfolioId, symbols);

        if (portfolioId == null || portfolioId.isEmpty()) {
            throw new IllegalArgumentException("Portfolio ID cannot be null or empty");
        }

        if (symbols == null || symbols.isEmpty()) {
            // If no symbols provided, return all trades for the portfolio
            return getAllTradesByTradePortfolioId(portfolioId);
        }

        // Convert input symbols to upper case for case-insensitive matching in MongoDB
        List<String> upperCaseSymbols = symbols.stream()
                .map(String::toUpperCase)
                .collect(Collectors.toList());

        // Use database-side filtering
        String userId = com.am.security.context.UserContext.getUserIdOrThrow();
        List<TradeDetails> filteredTrades = tradeDetailsService.findModelsByUserIdAndPortfolioIdAndSymbolInIgnoreCase(userId, portfolioId, upperCaseSymbols);
                
        enrichWithLivePrices(filteredTrades);
        return filteredTrades;
    }

    @Override
    public Page<TradeDetails> getTradesBySymbolsPage(String portfolioId, List<String> symbols, Pageable pageable) {
        return getTradesBySymbolsPageInternal(portfolioId, symbols, pageable, true);
    }

    @Override
    public Page<TradeDetails> getTradesBySymbolsPageWithoutLivePrices(
            String portfolioId, List<String> symbols, Pageable pageable) {
        return getTradesBySymbolsPageInternal(portfolioId, symbols, pageable, false);
    }

    private Page<TradeDetails> getTradesBySymbolsPageInternal(
            String portfolioId, List<String> symbols, Pageable pageable, boolean includeLivePrices) {
        String userId = com.am.security.context.UserContext.getUserIdOrThrow();
        log.info("Fetching paginated trades for user: {} portfolio: {} filtered by symbols: {}", userId, portfolioId, symbols);

        if (portfolioId == null || portfolioId.isEmpty()) {
            throw new IllegalArgumentException("Portfolio ID cannot be null or empty");
        }

        List<String> cleanSymbols = symbols == null ? java.util.Collections.emptyList() : symbols.stream()
                .filter(s -> s != null && !s.trim().isEmpty())
                .map(String::trim)
                .map(String::toUpperCase)
                .collect(Collectors.toList());

        org.springframework.data.domain.Pageable effectivePageable = (pageable != null && pageable.getSort().isSorted()) 
                ? pageable 
                : org.springframework.data.domain.PageRequest.of(
                        pageable != null ? pageable.getPageNumber() : 0, 
                        pageable != null ? pageable.getPageSize() : 20, 
                        org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "entryInfo.timestamp")
                                .and(org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.ASC, "tradeId")));

        var snapshot = lookupSnapshot(userId,
                "holdings|" + (includeLivePrices ? "live" : "fast") + "|" + userId + "|",
                "|" + portfolioId + "|" + effectivePageable.getPageNumber() + "|" + effectivePageable.getPageSize()
                        + "|" + effectivePageable.getSort() + "|" + String.join(",", cleanSymbols.stream().sorted().toList()),
                this::decodeHoldingsSnapshot);
        String snapshotKey = snapshot == null ? null : snapshot.key();
        Supplier<CachedTradePage> load = () -> shareInFlight(inFlightHoldings, snapshotKey,
                () -> computeAndCacheHoldingsPage(userId, snapshotKey, portfolioId, cleanSymbols, effectivePageable, includeLivePrices));
        CachedTradePage result;
        if (snapshot == null) {
            result = computeAndCacheHoldingsPage(userId, null, portfolioId, cleanSymbols, effectivePageable, includeLivePrices);
        } else if (snapshot.value() == null) {
            result = load.get();
        } else {
            if (snapshot.stale()) {
                triggerBackgroundRefresh(snapshotKey, userId, load::get);
            }
            result = snapshot.value();
        }
        return new PageImpl<>(result.content(), effectivePageable, result.totalElements());
    }

    private CachedTradePage computeAndCacheHoldingsPage(
            String userId, String snapshotKey, String portfolioId, List<String> cleanSymbols,
            Pageable effectivePageable, boolean includeLivePrices) {
        long dbStartNs = System.nanoTime();
        Page<TradeDetails> page;
        if (cleanSymbols.isEmpty()) {
            page = tradeDetailsService.findModelsByUserIdAndPortfolioId(userId, portfolioId, effectivePageable);
            if (effectivePageable.getPageNumber() == 0 && page.getTotalElements() == 0
                    && healOrphanedImportedTrades(portfolioId, userId)) {
                page = tradeDetailsService.findModelsByUserIdAndPortfolioId(userId, portfolioId, effectivePageable);
            }
        } else {
            page = tradeDetailsService.findModelsByUserIdAndPortfolioIdAndSymbolInIgnoreCase(userId, portfolioId, cleanSymbols, effectivePageable);
        }
        long dbMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dbStartNs);
        long enrichStartNs = System.nanoTime();
        boolean enriched = includeLivePrices && enrichWithLivePrices(page.getContent());
        log.info("[tradeRead] kind=holdings rows={} dbMs={} enrichMs={} cacheable={}",
                page.getNumberOfElements(), dbMs,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - enrichStartNs), enriched);
        CachedTradePage cachedPage = new CachedTradePage(page.getContent(), page.getTotalElements());
        // Live prices are best-effort enrichment. Cache the page regardless so
        // repeated reads can serve the durable holdings data immediately.
        if (!page.isEmpty()) {
            writeSnapshot(snapshotKey, cachedPage);
        }
        return cachedPage;
    }

    @Override
    public Page<TradeDetails> getTradesByFilters(
            List<String> portfolioIds,
            List<String> symbols,
            List<TradeStatus> statuses,
            LocalDate startDate,
            LocalDate endDate,
            List<String> strategies,
            Pageable pageable) {

        log.info(
                "Fetching trades with filters - portfolioIds: {}, symbols: {}, statuses: {}, startDate: {}, endDate: {}, strategies: {}",
                portfolioIds, symbols, statuses, startDate, endDate, strategies);

        if (portfolioIds == null || portfolioIds.isEmpty()) {
            throw new IllegalArgumentException("At least one portfolio ID must be provided");
        }

        LocalDateTime startDateTime = startDate != null ? startDate.atStartOfDay() : null;
        LocalDateTime endDateTime = endDate != null ? endDate.plusDays(1).atStartOfDay().minusNanos(1) : null;

        String userId = com.am.security.context.UserContext.getUserIdOrThrow();
        Page<TradeDetails> pagedTrades = tradeDetailsService.findByFilters(
                userId, portfolioIds, symbols, statuses, strategies, startDateTime, endDateTime, pageable);

        List<TradeDetails> content = pagedTrades.getContent();
        if (!content.isEmpty()) {
            enrichWithLivePrices(content);
        }

        return pagedTrades;
    }
    
    private boolean enrichWithLivePrices(List<TradeDetails> trades) {
        return enrichWithLivePrices(trades, false);
    }

    private boolean enrichWithLivePrices(List<TradeDetails> trades, boolean completePortfolio) {
        return enrichWithLivePrices(trades, completePortfolio, true);
    }

    @Override
    public List<TradeValuation> getOpenTradeValuations(List<String> tradeIds) {
        String userId = com.am.security.context.UserContext.getUserIdOrThrow();
        List<TradeDetails> trades = tradeDetailsService.findOpenModelsByUserIdAndTradeIds(
                userId, tradeIds.stream().distinct().toList());
        Map<String, QuoteFreshness> freshnessByTradeId = new ConcurrentHashMap<>();
        enrichWithLivePrices(trades, false, false, freshnessByTradeId);
        return trades.stream()
                .filter(trade -> trade.getMetrics() != null && trade.getCurrentPrice() != null
                        && trade.getCurrentPrice().signum() > 0)
                .map(trade -> {
                    var metrics = trade.getMetrics();
                    QuoteFreshness freshness = freshnessByTradeId.get(trade.getTradeId());
                    return new TradeValuation(
                            trade.getTradeId(),
                            trade.getCurrentPrice(),
                            metrics.getProfitLoss(),
                            metrics.getProfitLossPercentage(),
                            metrics.getTodayProfitLoss(),
                            metrics.getTodayProfitLossPercentage(),
                            metrics.getUnrealizedBasis(),
                            freshness != null ? freshness.quoteTimestamp() : null,
                            freshness != null && freshness.priceStale());
                }).toList();
    }

    private boolean enrichWithLivePrices(List<TradeDetails> trades, boolean completePortfolio, boolean persistRepairs) {
        return enrichWithLivePrices(trades, completePortfolio, persistRepairs, null);
    }

    private boolean enrichWithLivePrices(
            List<TradeDetails> trades,
            boolean completePortfolio,
            boolean persistRepairs,
            Map<String, QuoteFreshness> freshnessOut) {
        if (trades == null || trades.isEmpty()) {
            return true;
        }
        long startNs = System.nanoTime();
        long resolveMs = 0;
        long mfMs = 0;
        long quotesMs = 0;
        long histMs = 0;
        boolean resolutionSucceeded = true;

        Map<String, String> symbolBefore = new java.util.HashMap<>();
        for (TradeDetails trade : trades) {
            if (trade != null && trade.getTradeId() != null) {
                symbolBefore.put(trade.getTradeId(), trade.getSymbol());
            }
        }

        // ISIN + SYMBOL/NAME canonicalize for every open/closed trade on the read path.
        long resolveStartNs = System.nanoTime();
        try {
            if (portfolioSyncInstrumentResolver != null) {
                portfolioSyncInstrumentResolver.resolveForSync(trades);
            }
        } catch (Exception e) {
            resolutionSucceeded = false;
            log.warn("Symbol resolve during enrich failed: {}", e.getMessage());
        }
        resolveMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - resolveStartNs);

        List<TradeDetails> toPersist = trades.stream()
                .filter(t -> t != null && t.getTradeId() != null)
                .filter(t -> {
                    String before = symbolBefore.get(t.getTradeId());
                    String after = t.getSymbol();
                    return before == null ? after != null : !before.equalsIgnoreCase(after);
                })
                .collect(Collectors.toList());
        if (persistRepairs && !toPersist.isEmpty()) {
            try {
                tradeDetailsService.saveAllTradeDetails(toPersist);
                evictReadSnapshots(toPersist.get(0).getUserId());
                log.info("Persisted {} ISIN/SYMBOL-resolved tickers after enrich", toPersist.size());
            } catch (Exception e) {
                log.warn("Failed to persist resolved tickers: {}", e.getMessage());
            }
        }

        List<TradeDetails> openTrades = trades.stream()
                .filter(t -> TradeStatus.OPEN.equals(t.getStatus()) && t.getSymbol() != null)
                .collect(Collectors.toList());

        if (openTrades.isEmpty()) {
            return resolutionSucceeded;
        }

        // Scheme MF: EOD NAV + schemeName from am-parser (not equity LTP).
        List<TradeDetails> mfCandidates = classifySchemeMfTrades(openTrades);
        Set<TradeDetails> mfCandidateSet = Collections.newSetFromMap(new IdentityHashMap<>());
        mfCandidateSet.addAll(mfCandidates);

        List<String> symbols = openTrades.stream()
                .filter(t -> !mfCandidateSet.contains(t))
                .map(trade -> trade.getSymbol() != null ? trade.getSymbol().trim() : null)
                .filter(s -> s != null && !s.isEmpty())
                .filter(s -> !validationUtils.isValidIsin(s))
                .filter(s -> !SchemeMfInstrumentClassifier.isSchemeMfIsin(s))
                .distinct()
                .collect(Collectors.toList());

        if (symbols.isEmpty()) {
            long mfStartNs = System.nanoTime();
            List<TradeDetails> mfEnriched = applySchemeMfCatalog(mfCandidates, persistRepairs, freshnessOut);
            mfMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - mfStartNs);
            if (completePortfolio && !mfEnriched.isEmpty()) {
                refreshPortfolioTotalValues(openTrades);
            }
            log.info("[enrichWithLivePrices] trades={} open={} mf={} eqSymbols=0 resolveMs={} mfMs={} quotesMs=0 histMs=0 totalMs={}",
                    trades.size(), openTrades.size(), mfEnriched.size(), resolveMs, mfMs,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
            return resolutionSucceeded && openTrades.stream().allMatch(t ->
                    t.getCurrentPrice() != null && t.getCurrentPrice().signum() > 0);
        }

        // Run MF catalog lookup concurrently with equity quotes when both asset classes exist.
        CompletableFuture<List<TradeDetails>> mfFuture = null;
        AtomicLong mfElapsedMs = new AtomicLong(0);
        if (!mfCandidates.isEmpty()) {
            String authToken = com.am.security.context.UserContext.getToken();
            mfFuture = CompletableFuture.supplyAsync(() -> {
                long mfStartNs = System.nanoTime();
                if (authToken != null && !authToken.isBlank()) {
                    com.am.security.context.UserContext.setToken(authToken);
                }
                try {
                    return applySchemeMfCatalog(mfCandidates, persistRepairs, freshnessOut);
                } finally {
                    mfElapsedMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - mfStartNs));
                    if (authToken != null && !authToken.isBlank()) {
                        com.am.security.context.UserContext.clear();
                    }
                }
            }, getHistoricalCloseExecutor());
        }

        Map<String, MarketDataResponse> quotes = null;
        try {
            long quotesStartNs = System.nanoTime();
            quotes = marketDataApiClient.getQuotes(symbols);
            quotesMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - quotesStartNs);
        } catch (Exception e) {
            log.warn("Failed to fetch equity quotes for {} symbols; continuing with other asset classes: {}",
                    symbols.size(), e.getMessage());
        }

        List<TradeDetails> mfEnriched = List.of();
        boolean mfFailed = false;
        if (mfFuture != null) {
            try {
                mfEnriched = mfFuture.join();
            } catch (Exception e) {
                mfFailed = true;
                log.warn("Failed to enrich scheme MF trades; continuing with equity valuations: {}", e.getMessage());
            }
            mfMs = mfElapsedMs.get();
        }

        try {
            log.info("[enrichWithLivePrices] Live quotes received from API for {} symbols",
                    quotes != null ? quotes.size() : 0);

            if (quotes == null || quotes.isEmpty()) {
                if (completePortfolio && !mfEnriched.isEmpty()) {
                    refreshPortfolioTotalValues(openTrades);
                }
                log.info("[enrichWithLivePrices] trades={} open={} mf={} eqSymbols={} resolveMs={} mfMs={} quotesMs={} histMs=0 totalMs={}",
                        trades.size(), openTrades.size(), mfEnriched.size(), symbols.size(), resolveMs, mfMs, quotesMs,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
                return false;
            }

            List<TradeDetails> healZeroCost = new ArrayList<>();
            LocalDate previousDate = resolvePreviousTradingDate(LocalDate.now(clock.withZone(MARKET_ZONE)));
            final Map<String, MarketDataResponse> resolvedQuotes = quotes;
            List<EquityPrice> equityPrices = openTrades.stream()
                    .filter(trade -> !mfCandidateSet.contains(trade))
                    .map(trade -> resolveEquityPrice(trade, resolvedQuotes))
                    .filter(java.util.Objects::nonNull)
                    .toList();
            long histStartNs = System.nanoTime();
            Map<LocalDate, Map<String, Double>> historicalCloses = fetchHistoricalCloses(equityPrices, previousDate);
            histMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - histStartNs);
            equityPrices.forEach(pricing -> {
                TradeDetails trade = pricing.trade();
                String cleanSymbol = pricing.symbol();
                trade.setCurrentPrice(pricing.currentPrice());
                if (freshnessOut != null && trade.getTradeId() != null) {
                    freshnessOut.put(trade.getTradeId(),
                            new QuoteFreshness(pricing.quoteTimestamp(), pricing.priceStale()));
                }

                if (trade.getTradePositionType() == null) {
                    trade.setTradePositionType(am.trade.models.enums.TradePositionType.LONG);
                }

                if (trade.getMetrics() == null) {
                    trade.setMetrics(new am.trade.common.models.TradeMetrics());
                }
                // Clear stale metrics so unknown-cost rows cannot keep inflated P&L.
                trade.getMetrics().setProfitLoss(null);
                trade.getMetrics().setProfitLossPercentage(null);
                trade.getMetrics().setTodayProfitLoss(null);
                trade.getMetrics().setTodayProfitLossPercentage(null);
                trade.getMetrics().setUnrealizedBasis(null);

                Integer qty = trade.getEntryInfo() != null ? trade.getEntryInfo().getQuantity() : null;
                if (qty == null || qty <= 0) {
                    return;
                }
                BigDecimal quantity = BigDecimal.valueOf(qty);
                BigDecimal currentPrc = trade.getCurrentPrice();

                // Heal legacy email imports that persisted entry price as 0 — never use live LTP as mark.
                BigDecimal rawEntry = trade.getEntryInfo() != null ? trade.getEntryInfo().getPrice() : null;
                boolean healed = false;
                if (rawEntry != null && rawEntry.compareTo(BigDecimal.ZERO) <= 0) {
                    trade.getEntryInfo().setPrice(null);
                    if (trade.getEntryInfo().getTotalValue() != null
                            && trade.getEntryInfo().getTotalValue().compareTo(BigDecimal.ZERO) <= 0) {
                        trade.getEntryInfo().setTotalValue(null);
                    }
                    healed = true;
                }
                // Detect scale/statement errors (e.g. BSE ₹36.81 vs LTP ₹3665 ≈ 100×).
                // Do not clear yet — only drop entry when an import-mark fallback exists so
                // real multi-baggers without a mark keep their cost basis.
                if (pricing.importDate() != null) {
                    Double histClose = historicalCloses.getOrDefault(pricing.importDate(), Map.of()).get(cleanSymbol);
                    if (histClose != null && histClose > 0) {
                        trade.setImportMarkPrice(BigDecimal.valueOf(histClose));
                        healed = true;
                    }
                }
                if (pricing.absurdEntry()) {
                    BigDecimal mark = trade.getImportMarkPrice();
                    boolean hasMarkFallback = mark != null && mark.compareTo(BigDecimal.ZERO) > 0;
                    if (hasMarkFallback) {
                        trade.getEntryInfo().setPrice(null);
                        if (trade.getEntryInfo().getTotalValue() != null) {
                            trade.getEntryInfo().setTotalValue(null);
                        }
                        healed = true;
                    } else {
                        log.warn(
                                "Keeping entry for {} despite absurd vs LTP — no import-mark fallback",
                                cleanSymbol);
                    }
                }
                if (healed) {
                    healZeroCost.add(trade);
                }

                BigDecimal entryPrice = resolveEntryUnitCost(trade, quantity);
                boolean hasCost = entryPrice != null && entryPrice.compareTo(BigDecimal.ZERO) > 0;
                BigDecimal importMark = trade.getImportMarkPrice();
                boolean hasImportMark = importMark != null && importMark.compareTo(BigDecimal.ZERO) > 0;

                // 1D P&L — same formula as Portfolio (LTP − previousClose) × qty.
                // Live OHLC often omits/collapses previousClose; hist close is Trade's
                // equivalent of Portfolio's Mongo previousClose fallback.
                Double previousClose = pricing.previousClose();
                if (!isUsablePrior(previousClose, currentPrc)) {
                    previousClose = historicalCloses.getOrDefault(previousDate, Map.of()).get(cleanSymbol);
                }
                if (previousClose != null && Double.isFinite(previousClose) && previousClose > 0) {
                    BigDecimal prev = BigDecimal.valueOf(previousClose);
                    BigDecimal dayPerUnit = currentPrc.subtract(prev);
                    if (am.trade.models.enums.TradePositionType.SHORT.equals(trade.getTradePositionType())) {
                        dayPerUnit = prev.subtract(currentPrc);
                    }
                    BigDecimal dayPnl = dayPerUnit.multiply(quantity);
                    trade.getMetrics().setTodayProfitLoss(dayPnl);
                    BigDecimal dayPct = dayPerUnit
                            .divide(prev, DECIMAL_SCALE, ROUNDING_MODE)
                            .multiply(BigDecimal.valueOf(100));
                    trade.getMetrics().setTodayProfitLossPercentage(dayPct);
                }

                // Overall unrealized: cost OR import mark only — never copy 1D into overall.
                BigDecimal baseline = null;
                String basis = null;
                if (hasCost) {
                    baseline = entryPrice;
                    basis = "COST";
                } else if (hasImportMark) {
                    baseline = importMark;
                    basis = "IMPORT_MARK";
                }

                if (baseline != null) {
                    BigDecimal pnlPerUnit;
                    if (am.trade.models.enums.TradePositionType.SHORT.equals(trade.getTradePositionType())) {
                        pnlPerUnit = baseline.subtract(currentPrc);
                    } else {
                        pnlPerUnit = currentPrc.subtract(baseline);
                    }
                    trade.getMetrics().setProfitLoss(pnlPerUnit.multiply(quantity));
                    trade.getMetrics().setProfitLossPercentage(
                            pnlPerUnit.divide(baseline, DECIMAL_SCALE, ROUNDING_MODE)
                                    .multiply(BigDecimal.valueOf(100)));
                    trade.getMetrics().setUnrealizedBasis(basis);
                }
            });

            if (persistRepairs && !healZeroCost.isEmpty()) {
                try {
                    tradeDetailsService.saveAllTradeDetails(healZeroCost);
                    evictReadSnapshots(healZeroCost.get(0).getUserId());
                    log.info("Healed {} zero-cost imported holdings to null entry price", healZeroCost.size());
                } catch (Exception e) {
                    log.warn("Failed to persist zero-cost entry heal: {}", e.getMessage());
                }
            }

            // Persist portfolio card totalValue from live/import marks (LTP itself stays in-memory).
            if (completePortfolio) {
                refreshPortfolioTotalValues(openTrades);
            }
            log.info("[enrichWithLivePrices] trades={} open={} mf={} eqSymbols={} resolveMs={} mfMs={} quotesMs={} histMs={} totalMs={}",
                    trades.size(), openTrades.size(), mfEnriched.size(), symbols.size(), resolveMs, mfMs, quotesMs, histMs,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
            return resolutionSucceeded && !mfFailed
                    && equityPrices.size() == openTrades.size() - mfCandidateSet.size()
                    && mfEnriched.stream().allMatch(t ->
                            t.getCurrentPrice() != null && t.getCurrentPrice().signum() > 0);
        } catch (Exception e) {
            log.error("Error enriching trades with live prices", e);
            return false;
        }
    }

    private List<TradeDetails> classifySchemeMfTrades(List<TradeDetails> openTrades) {
        List<TradeDetails> mfTrades = new ArrayList<>();
        for (TradeDetails trade : openTrades) {
            if (trade == null) {
                continue;
            }
            String isin = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getIsin() : null;
            String symbol = trade.getSymbol();
            String name = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getDescription() : null;
            if (!SchemeMfInstrumentClassifier.quarantineEquityLtp(symbol, isin, name)) {
                continue;
            }
            String key = SchemeMfInstrumentClassifier.schemeMfIsinKey(symbol, isin);
            if (key == null) {
                continue;
            }
            mfTrades.add(trade);
        }
        return mfTrades;
    }

    /**
     * Apply am-parser EOD NAV + schemeName to scheme MF open trades.
     *
     * @return trades that received catalog handling (skip equity quotes for these)
     */
    private List<TradeDetails> applySchemeMfCatalog(
            List<TradeDetails> mfTrades,
            boolean persistRepairs,
            Map<String, QuoteFreshness> freshnessOut) {
        if (mfTrades == null || mfTrades.isEmpty()) {
            return List.of();
        }

        Map<String, String> mfQueriesByIsin = new LinkedHashMap<>();
        for (TradeDetails trade : mfTrades) {
            String isin = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getIsin() : null;
            String key = SchemeMfInstrumentClassifier.schemeMfIsinKey(trade.getSymbol(), isin);
            if (key == null && SchemeMfInstrumentClassifier.isSchemeMfIsin(isin)) {
                key = isin.trim().toUpperCase();
            }
            if (key == null) {
                continue;
            }
            String brokerDesc = SchemeMfInstrumentClassifier.usableSchemeMfBrokerDescription(
                    trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getDescription() : null,
                    key);
            if (brokerDesc != null || !mfQueriesByIsin.containsKey(key)) {
                mfQueriesByIsin.putIfAbsent(key, brokerDesc);
                if (brokerDesc != null && mfQueriesByIsin.get(key) == null) {
                    mfQueriesByIsin.put(key, brokerDesc);
                }
            }
        }
        Map<String, MutualFundNavMark> marksByIsin = Map.of();
        if (!mfQueriesByIsin.isEmpty()) {
            try {
                Map<String, MutualFundNavMark> resolved = mutualFundNavClient.resolveMarks(mfQueriesByIsin);
                marksByIsin = resolved != null ? resolved : Map.of();
            } catch (Exception e) {
                log.warn("MF catalog batch resolve failed count={}: {}", mfQueriesByIsin.size(), e.getMessage());
            }
        }

        List<TradeDetails> enriched = new ArrayList<>();
        List<TradeDetails> toPersist = new ArrayList<>();
        int pricedCount = 0;
        for (TradeDetails trade : mfTrades) {
            String isin = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getIsin() : null;
            String key = SchemeMfInstrumentClassifier.schemeMfIsinKey(trade.getSymbol(), isin);
            if (key == null && SchemeMfInstrumentClassifier.isSchemeMfIsin(isin)) {
                key = isin.trim().toUpperCase();
            }
            if (key == null) {
                continue;
            }
            String brokerDesc = SchemeMfInstrumentClassifier.usableSchemeMfBrokerDescription(
                    trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getDescription() : null,
                    key);
            MutualFundNavMark mark = marksByIsin.get(key);

            boolean changed = false;
            InstrumentInfo info = trade.getInstrumentInfo();
            if (info == null) {
                info = new InstrumentInfo();
                trade.setInstrumentInfo(info);
                changed = true;
            }
            if (info.getIsin() == null || info.getIsin().isBlank()
                    || !key.equalsIgnoreCase(info.getIsin().trim())) {
                info.setIsin(key);
                changed = true;
            }

            String schemeName = mark != null ? mark.schemeName() : null;
            String displayName = SchemeMfDisplayNames.resolveDisplayName(schemeName, brokerDesc, key);
            String displaySymbol = SchemeMfDisplayNames.resolveDisplaySymbol(schemeName, brokerDesc, key);
            if (displayName != null && !displayName.equals(info.getDescription())) {
                info.setDescription(displayName);
                changed = true;
            }
            if (displaySymbol != null
                    && (trade.getSymbol() == null || !displaySymbol.equals(trade.getSymbol()))) {
                trade.setSymbol(displaySymbol);
                info.setSymbol(displaySymbol);
                changed = true;
            }

            if (mark == null || !key.equalsIgnoreCase(mark.isin()) || mark.nav() <= 0) {
                if (freshnessOut != null) {
                    // The valuation endpoint must not reuse a stored price with unverified NAV identity.
                    trade.setCurrentPrice(null);
                }
                if (changed && trade.getTradeId() != null) {
                    toPersist.add(trade);
                }
                enriched.add(trade);
                continue;
            }

            trade.setCurrentPrice(BigDecimal.valueOf(mark.nav()));
            pricedCount++;
            if (freshnessOut != null && trade.getTradeId() != null) {
                freshnessOut.put(
                        trade.getTradeId(),
                        new QuoteFreshness(toMfNavTimestamp(mark.navDate()), mark.lastKnown() || isMfNavStale(mark.navDate())));
            }
            if (trade.getTradePositionType() == null) {
                trade.setTradePositionType(am.trade.models.enums.TradePositionType.LONG);
            }
            if (trade.getMetrics() == null) {
                trade.setMetrics(new am.trade.common.models.TradeMetrics());
            }
            trade.getMetrics().setProfitLoss(null);
            trade.getMetrics().setProfitLossPercentage(null);
            trade.getMetrics().setTodayProfitLoss(null);
            trade.getMetrics().setTodayProfitLossPercentage(null);
            trade.getMetrics().setUnrealizedBasis(null);

            Integer qty = trade.getEntryInfo() != null ? trade.getEntryInfo().getQuantity() : null;
            if (qty != null && qty > 0) {
                BigDecimal quantity = BigDecimal.valueOf(qty);
                BigDecimal currentPrc = trade.getCurrentPrice();
                if (mark.previousNav() != null && mark.previousNav() > 0) {
                    BigDecimal prev = BigDecimal.valueOf(mark.previousNav());
                    BigDecimal dayPerUnit = currentPrc.subtract(prev);
                    if (am.trade.models.enums.TradePositionType.SHORT.equals(trade.getTradePositionType())) {
                        dayPerUnit = prev.subtract(currentPrc);
                    }
                    trade.getMetrics().setTodayProfitLoss(dayPerUnit.multiply(quantity));
                    trade.getMetrics().setTodayProfitLossPercentage(
                            dayPerUnit.divide(prev, DECIMAL_SCALE, ROUNDING_MODE)
                                    .multiply(BigDecimal.valueOf(100)));
                }

                BigDecimal entryPrice = resolveEntryUnitCost(trade, quantity);
                boolean hasCost = entryPrice != null && entryPrice.compareTo(BigDecimal.ZERO) > 0;
                BigDecimal importMark = trade.getImportMarkPrice();
                boolean hasImportMark = importMark != null && importMark.compareTo(BigDecimal.ZERO) > 0;
                BigDecimal baseline = null;
                String basis = null;
                if (hasCost) {
                    baseline = entryPrice;
                    basis = "COST";
                } else if (hasImportMark) {
                    baseline = importMark;
                    basis = "IMPORT_MARK";
                }
                if (baseline != null) {
                    BigDecimal pnlPerUnit = am.trade.models.enums.TradePositionType.SHORT.equals(
                            trade.getTradePositionType())
                            ? baseline.subtract(currentPrc)
                            : currentPrc.subtract(baseline);
                    trade.getMetrics().setProfitLoss(pnlPerUnit.multiply(quantity));
                    trade.getMetrics().setProfitLossPercentage(
                            pnlPerUnit.divide(baseline, DECIMAL_SCALE, ROUNDING_MODE)
                                    .multiply(BigDecimal.valueOf(100)));
                    trade.getMetrics().setUnrealizedBasis(basis);
                }
            }

            enriched.add(trade);
            if (changed && trade.getTradeId() != null) {
                toPersist.add(trade);
            }
        }

        if (persistRepairs && !toPersist.isEmpty()) {
            try {
                tradeDetailsService.saveAllTradeDetails(toPersist);
                evictReadSnapshots(toPersist.get(0).getUserId());
                log.info("Persisted {} scheme MF ISIN/name heals after catalog enrich", toPersist.size());
            } catch (Exception e) {
                log.warn("Failed to persist MF catalog heals: {}", e.getMessage());
            }
        }
        log.info("[enrichWithLivePrices] MF catalog priced {} / {} scheme trades (handled={})",
                pricedCount, mfTrades.size(), enriched.size());
        return enriched;
    }

    private EquityPrice resolveEquityPrice(TradeDetails trade, Map<String, MarketDataResponse> quotes) {
        String rawSymbol = trade.getSymbol().trim();
        String symbol = rawSymbol.substring(rawSymbol.lastIndexOf(':') + 1);
        MarketDataResponse quote = quotes.get(symbol);
        if (quote == null) {
            quote = quotes.get(symbol.toUpperCase(java.util.Locale.ROOT));
        }
        if (quote == null) {
            quote = quotes.get(rawSymbol);
        }
        Double price = quote == null ? null : quote.getLastPrice();
        if (price == null || !Double.isFinite(price) || price <= 0) {
            return null;
        }
        BigDecimal currentPrice = BigDecimal.valueOf(price);
        var entry = trade.getEntryInfo();
        BigDecimal entryPrice = entry == null ? null : entry.getPrice();
        boolean absurdEntry = false;
        if (entryPrice != null && entryPrice.signum() > 0) {
            BigDecimal ratio = currentPrice.divide(entryPrice, DECIMAL_SCALE, ROUNDING_MODE);
            absurdEntry = ratio.compareTo(ABSURD_ENTRY_RATIO_HIGH) > 0
                    || ratio.compareTo(ABSURD_ENTRY_RATIO_LOW) < 0;
        }
        BigDecimal importMark = trade.getImportMarkPrice();
        LocalDate importDate = null;
        if (entry != null && entry.getTimestamp() != null
                && (importMark == null || importMark.signum() <= 0)
                && (entryPrice == null || entryPrice.signum() <= 0 || absurdEntry)) {
            importDate = entry.getTimestamp().toLocalDate();
        }
        return new EquityPrice(
                trade,
                symbol,
                currentPrice,
                quote.resolvePreviousClose(),
                importDate,
                absurdEntry,
                quote.getTimestamp() != null ? quote.getTimestamp() : (!quote.isStale() ? clock.instant() : null),
                quote.isStale());
    }

    private Instant toMfNavTimestamp(LocalDate navDate) {
        return navDate == null
                ? null
                : navDate.atTime(NseMarketCalendar.SESSION_CLOSE).atZone(MARKET_ZONE).toInstant();
    }

    private boolean isMfNavStale(LocalDate navDate) {
        if (navDate == null) {
            return true;
        }
        Set<LocalDate> holidays = NseMarketCalendar.parseHolidays(nseHolidaysCsv);
        LocalDate todayIst = LocalDate.now(clock.withZone(MARKET_ZONE));
        LocalDate minExpected = NseMarketCalendar.previousTradingDay(todayIst, holidays);
        return navDate.isBefore(minExpected);
    }

    private Map<LocalDate, Map<String, Double>> fetchHistoricalCloses(List<EquityPrice> prices, LocalDate previousDate) {
        Map<LocalDate, Set<String>> symbolsByDate = new LinkedHashMap<>();
        for (EquityPrice price : prices) {
            var entry = price.trade().getEntryInfo();
            if (price.symbol().isBlank() || entry == null || entry.getQuantity() == null || entry.getQuantity() <= 0) {
                continue;
            }
            if (price.importDate() != null) {
                symbolsByDate.computeIfAbsent(price.importDate(), date -> new LinkedHashSet<>()).add(price.symbol());
            }
            if (!isUsablePrior(price.previousClose(), price.currentPrice())) {
                symbolsByDate.computeIfAbsent(previousDate, date -> new LinkedHashSet<>()).add(price.symbol());
            }
        }
        if (symbolsByDate.isEmpty()) {
            return Map.of();
        }
        if (symbolsByDate.size() == 1) {
            Map<LocalDate, Map<String, Double>> closes = new HashMap<>();
            symbolsByDate.forEach((date, symbols) -> {
                try {
                    Map<String, Double> bySymbol = marketDataApiClient.getClosesOnOrBefore(List.copyOf(symbols), date);
                    if (bySymbol != null) {
                        closes.put(date, bySymbol);
                    }
                } catch (Exception e) {
                    log.warn("Historical close lookup failed for {}: {}", date, e.getMessage());
                }
            });
            return closes;
        }
        // Preserve caller JWT on worker threads so MarketDataApiClient forwards user auth.
        String authToken = com.am.security.context.UserContext.getToken();
        Map<LocalDate, Map<String, Double>> closes = new ConcurrentHashMap<>();
        List<CompletableFuture<Void>> futures = new ArrayList<>(symbolsByDate.size());
        symbolsByDate.forEach((date, symbols) -> futures.add(CompletableFuture.runAsync(() -> {
            if (authToken != null && !authToken.isBlank()) {
                com.am.security.context.UserContext.setToken(authToken);
            }
            try {
                Map<String, Double> bySymbol = marketDataApiClient.getClosesOnOrBefore(List.copyOf(symbols), date);
                if (bySymbol != null) {
                    closes.put(date, bySymbol);
                }
            } catch (Exception e) {
                log.warn("Historical close lookup failed for {}: {}", date, e.getMessage());
            } finally {
                if (authToken != null && !authToken.isBlank()) {
                    com.am.security.context.UserContext.clear();
                }
            }
        }, getHistoricalCloseExecutor())));
        futures.forEach(CompletableFuture::join);
        return closes;
    }

    private static boolean isUsablePrior(Double prior, BigDecimal lastPrice) {
        if (prior == null || !Double.isFinite(prior) || prior <= 0) {
            return false;
        }
        if (lastPrice == null) {
            return true;
        }
        return Math.abs(prior - lastPrice.doubleValue()) > 1e-6;
    }

    /**
     * After live enrich, rewrite {@code metrics.totalValue} so Trade portfolio cards
     * show market value for unknown-cost demat books instead of ₹0.
     */
    private void refreshPortfolioTotalValues(List<TradeDetails> openTrades) {
        if (openTrades == null || openTrades.isEmpty()) {
            return;
        }
        Map<String, BigDecimal> totals = new HashMap<>();
        for (TradeDetails trade : openTrades) {
            if (trade == null || trade.getPortfolioId() == null || trade.getPortfolioId().isBlank()) {
                continue;
            }
            BigDecimal piece = TradeProcessingServiceImpl.resolvePositionMarketOrCostValue(trade);
            totals.merge(trade.getPortfolioId(), piece, BigDecimal::add);
        }
        for (Map.Entry<String, BigDecimal> entry : totals.entrySet()) {
            if (entry.getValue().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            try {
                Optional<PortfolioModel> opt = portfolioService.findByPortfolioId(entry.getKey());
                if (opt.isEmpty()) {
                    continue;
                }
                PortfolioModel portfolio = opt.get();
                PortfolioMetrics metrics = portfolio.getMetrics();
                if (metrics == null) {
                    metrics = PortfolioMetrics.builder().build();
                    portfolio.setMetrics(metrics);
                }
                BigDecimal existing = metrics.getTotalValue();
                if (existing != null
                        && existing.compareTo(BigDecimal.ZERO) > 0
                        && existing.subtract(entry.getValue()).abs().compareTo(BigDecimal.ONE) <= 0) {
                    continue;
                }
                if (portfolioService.updatePortfolioValueIfPresent(portfolio, entry.getValue())) {
                    evictPortfolioSummaryCache();
                    log.info("Refreshed portfolio {} totalValue to {}", entry.getKey(), entry.getValue());
                }
            } catch (Exception e) {
                log.warn("Failed to refresh totalValue for portfolio {}: {}", entry.getKey(), e.getMessage());
            }
        }
    }

    private void evictPortfolioSummaryCache() {
        try {
            var cache = cacheManager.getCache("portfolioSummary");
            if (cache != null) {
                cache.clear();
            }
        } catch (Exception e) {
            log.warn("Could not evict portfolioSummary cache: {}", e.getMessage());
        }
    }

}
