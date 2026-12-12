package am.trade.api.service.impl;

import am.trade.api.client.AmPortfolioDemoClient;
import am.trade.api.service.PortfolioSummaryService;
import am.trade.common.models.PortfolioMetrics;
import am.trade.common.models.PortfolioModel;
import am.trade.common.models.AssetAllocation;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import am.trade.common.util.CdslAggregatorBooks;
import am.trade.services.service.PortfolioService;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.impl.TradeProcessingServiceImpl;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Implementation of the Portfolio Summary Service
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PortfolioSummaryServiceImpl implements PortfolioSummaryService {

    private static final String DEMO_DISPLAY_NAME = "Demo Portfolio";
    private static final int TRADE_ID_BATCH_SIZE = 200;

    private final PortfolioService portfolioService;
    private final TradeDetailsService tradeDetailsService;
    private final AmPortfolioDemoClient amPortfolioDemoClient;

    @Value("${app.demo.portfolio-id:}")
    private String demoPortfolioId;

    @Override
    public PortfolioModel getPortfolioSummary(String portfolioId) {
        log.debug("Getting portfolio summary for portfolioId: {}", portfolioId);
        
        if (portfolioId == null || portfolioId.trim().isEmpty()) {
            throw new IllegalArgumentException("Portfolio ID cannot be null or empty");
        }
        
        // Get the complete portfolio with all trades and metrics
        Optional<PortfolioModel> portfolio = portfolioService.findByPortfolioId(portfolioId);
        
        if (portfolio.isEmpty()) {
            PortfolioModel remapped = tryRemapPersonalDemoContent(portfolioId);
            if (remapped != null) {
                return remapped;
            }
            log.warn("Portfolio not found with ID: {}", portfolioId);
            throw new IllegalArgumentException("Portfolio not found with ID: " + portfolioId);
        }

        if (isDemoPortfolioId(portfolio.get().getPortfolioId())) {
            return cloneDemoPortfolio(portfolio.get(), portfolio.get().getOwnerId(), portfolioId);
        }
        
        return portfolio.get();
    }

    @Override
    public List<AssetAllocation> getAssetAllocation(String portfolioId) {
        log.debug("Getting asset allocation for portfolioId: {}", portfolioId);
        
        if (portfolioId == null || portfolioId.trim().isEmpty()) {
            throw new IllegalArgumentException("Portfolio ID cannot be null or empty");
        }
        
        // Get the portfolio model which contains asset allocations
        Optional<PortfolioModel> portfolio = portfolioService.findByPortfolioId(portfolioId);
        
        if (portfolio.isEmpty()) {
            log.warn("Portfolio not found with ID: {}", portfolioId);
            throw new IllegalArgumentException("Portfolio not found with ID: " + portfolioId);
        }
        
        return portfolio.get().getAssetAllocations();
    }

    @Override
    public Map<LocalDate, Double> getPortfolioPerformance(String portfolioId, LocalDate startDate, LocalDate endDate) {
        log.debug("Getting portfolio performance for portfolioId: {} from {} to {}", portfolioId, startDate, endDate);
        
        if (portfolioId == null || portfolioId.trim().isEmpty()) {
            throw new IllegalArgumentException("Portfolio ID cannot be null or empty");
        }
        
        if (startDate == null || endDate == null) {
            throw new IllegalArgumentException("Start date and end date cannot be null");
        }
        
        if (startDate.isAfter(endDate)) {
            throw new IllegalArgumentException("Start date cannot be after end date");
        }
        
        // Get the portfolio with all trades
        Optional<PortfolioModel> portfolio = portfolioService.findByPortfolioId(portfolioId);
        
        if (portfolio.isEmpty()) {
            log.warn("Portfolio not found with ID: {}", portfolioId);
            throw new IllegalArgumentException("Portfolio not found with ID: " + portfolioId);
        }

        List<String> portfolioTradeIds = portfolio.get().getTradeIds();

        List<TradeDetails> trades = tradeDetailsService.findModelsByTradeIds(portfolioTradeIds);
        
        // Calculate daily performance based on trade data
        // This is a simplified version - actual implementation would depend on specific performance calculation logic
        Map<LocalDate, Double> performance = new HashMap<>();
        
        // Get trades in the date range
        List<TradeDetails> relevantTrades = trades.stream()
            .filter(trade -> {
                LocalDate tradeDate = trade.getTradeDate();
                return tradeDate != null && !tradeDate.isBefore(startDate) && !tradeDate.isAfter(endDate);
            })
            .collect(Collectors.toList());
        
        // Group trades by date and calculate daily performance
        Map<LocalDate, List<TradeDetails>> tradesByDate = relevantTrades.stream()
            .collect(Collectors.groupingBy(TradeDetails::getTradeDate));
        
        // For each day in the range, calculate performance
        LocalDate currentDate = startDate;
        Double cumulativePerformance = 0.0;
        
        while (!currentDate.isAfter(endDate)) {
            // Add current day's profit/loss to cumulative performance
            List<TradeDetails> dailyTrades = tradesByDate.getOrDefault(currentDate, List.of());
            Double dailyProfitLoss = dailyTrades.stream()
                .map(TradeDetails::getMetrics)
                .filter(Objects::nonNull)
                .map(TradeMetrics::getProfitLoss)
                .filter(Objects::nonNull)
                .mapToDouble(BigDecimal::doubleValue)
                .sum();
            
            cumulativePerformance += dailyProfitLoss;
            performance.put(currentDate, cumulativePerformance);
            
            currentDate = currentDate.plusDays(1);
        }
        
        return performance;
    }

    @Override
    public Map<String, PortfolioModel> comparePortfolios(List<String> portfolioIds) {
        log.debug("Comparing portfolios: {}", portfolioIds);
        
        if (portfolioIds == null || portfolioIds.isEmpty()) {
            throw new IllegalArgumentException("Portfolio IDs list cannot be null or empty");
        }
        
        Map<String, PortfolioModel> portfolioMap = new HashMap<>();
        
        for (String portfolioId : portfolioIds) {
            try {
                PortfolioModel portfolio = getPortfolioSummary(portfolioId);
                portfolioMap.put(portfolioId, portfolio);
            } catch (Exception e) {
                log.warn("Error getting portfolio with ID: {}", portfolioId, e);
                // Skip portfolios that cannot be retrieved
            }
        }
        
        if (portfolioMap.isEmpty()) {
            throw new IllegalArgumentException("None of the requested portfolios could be found");
        }
        
        return portfolioMap;
    }
    
    public boolean containsDemoPortfolio(List<PortfolioModel> result) {
        if (result == null || result.isEmpty()) return false;
        return result.stream().anyMatch(p ->
                p != null && (isDemoPortfolioId(p.getPortfolioId())
                        || DEMO_DISPLAY_NAME.equalsIgnoreCase(
                                p.getName() != null ? p.getName().trim() : "")));
    }

    @Override
    // Never cache Demo / empty — otherwise a late Kafka upsert stays invisible until TTL.
    @Cacheable(
            value = "portfolioSummary",
            key = "#ownerId",
            unless = "#result == null || #result.isEmpty() || #root.target.containsDemoPortfolio(#result)")
    public List<PortfolioModel> getPortfolioSummariesByOwnerId(String ownerId) {
        log.debug("Getting portfolio summaries for ownerId: {}", ownerId);
        
        if (ownerId == null || ownerId.trim().isEmpty()) {
            throw new IllegalArgumentException("Owner ID cannot be null or empty");
        }
        
        List<PortfolioModel> portfolios = portfolioService.findByOwnerId(ownerId);
        if (portfolios == null) {
            portfolios = List.of();
        }

        portfolios = dropEmptyCdslAggregatorShells(portfolios);
        boolean hasUserPortfolio = portfolios.stream().anyMatch(p -> p != null
                && !isDemoNamed(p) && !isDemoPortfolioId(p.getPortfolioId())
                && !"PAPER".equalsIgnoreCase(p.getKind()));
        // Personal DEMO stubs persisted on inject must not survive once am-portfolio
        // soft-hides Demo (real broker present → ensure returns null).
        String ensuredPersonalDemoId = hasUserPortfolio
                ? null : amPortfolioDemoClient.ensurePersonalDemoId(ownerId);
        portfolios = normalizeOwnerPortfolios(portfolios, ownerId, ensuredPersonalDemoId);
        portfolios = dropEmptyCdslAggregatorShells(portfolios);
        if (ensuredPersonalDemoId == null || ensuredPersonalDemoId.isBlank()) {
            portfolios = dropDemoNamedRows(portfolios, ownerId);
        } else {
            portfolios = keepOnlyMatchingDemoId(portfolios, ensuredPersonalDemoId);
        }

        if (!containsDemoPortfolio(portfolios)) {
            PortfolioModel injected = tryInjectDemo(ownerId, ensuredPersonalDemoId);
            if (injected != null) {
                List<PortfolioModel> withDemo = new ArrayList<>(portfolios);
                withDemo.add(injected);
                portfolios = withDemo;
                log.info("Injected demo portfolio {} for ownerId {} (template={})",
                        injected.getPortfolioId(), ownerId, demoPortfolioId);
            }
        }

        // Unknown-cost demat books often persist metrics.totalValue=0; refresh from
        // trade live/import marks so portfolio cards match holdings market value.
        refreshTotalValuesFromTrades(portfolios);
        Map<String, List<TradeDetails>> tradesByPortfolioId = loadTradesForPortfoliosWithoutTradeIds(portfolios);

        // Legacy books may have no tradeIds list. Their trade history still belongs
        // in Analysis, while their current value is zero when every trade is closed.
        refreshLegacyPortfolioValues(portfolios, tradesByPortfolioId);

        return portfolios;
    }

    private void refreshLegacyPortfolioValues(List<PortfolioModel> portfolios,
                                               Map<String, List<TradeDetails>> tradesByPortfolioId) {
        for (PortfolioModel portfolio : portfolios) {
            if (portfolio.getTradeIds() != null && !portfolio.getTradeIds().isEmpty()) continue;
            List<TradeDetails> legacyTrades = tradesByPortfolioId.get(portfolio.getPortfolioId());
            if (legacyTrades == null || legacyTrades.isEmpty()) continue;

            // Older imported books can have trade records but no tradeIds array.
            // Reconcile from the owner-scoped trade rows so stale snapshot value
            // does not survive simply because the portfolio's ID list is absent.
            List<TradeDetails> ownedTrades = legacyTrades.stream()
                    .filter(Objects::nonNull)
                    .filter(t -> portfolio.getOwnerId() != null
                            && portfolio.getOwnerId().equals(t.getUserId()))
                    .toList();
            if (ownedTrades.isEmpty()
                    || ownedTrades.stream().anyMatch(PortfolioSummaryServiceImpl::isOpenOrUnknown)) continue;

            setTotalTrades(portfolio, ownedTrades.size());
            setOpenPositions(portfolio, 0);
            applyRefreshedTotalValue(portfolio, BigDecimal.ZERO);
        }
    }

    private static boolean isOpenOrUnknown(TradeDetails trade) {
        return trade == null || trade.getStatus() == null
                || trade.getStatus() == am.trade.models.enums.TradeStatus.OPEN;
    }

    private Map<String, List<TradeDetails>> loadTradesForPortfoliosWithoutTradeIds(
            List<PortfolioModel> portfolios) {
        List<String> portfolioIds = portfolios.stream()
                .filter(Objects::nonNull)
                .filter(p -> p.getTradeIds() == null || p.getTradeIds().isEmpty())
                .map(PortfolioModel::getPortfolioId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (portfolioIds.isEmpty()) return Map.of();
        try {
            List<TradeDetails> trades = tradeDetailsService.findByPortfolioIdIn(portfolioIds);
            if (trades == null || trades.isEmpty()) return Map.of();
            return trades.stream()
                    .filter(Objects::nonNull)
                    .filter(t -> t.getPortfolioId() != null)
                    .collect(Collectors.groupingBy(TradeDetails::getPortfolioId));
        } catch (Exception e) {
            log.warn("Could not classify legacy portfolios without tradeIds; retaining those summaries", e);
            return Map.of();
        }
    }

    private void refreshTotalValuesFromTrades(List<PortfolioModel> portfolios) {
        List<String> ids = portfolios.stream()
                .map(PortfolioModel::getTradeIds)
                .filter(Objects::nonNull)
                .flatMap(List::stream)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<String, BigDecimal> values = new HashMap<>();
        Map<String, TradeDetails> tradesById = new HashMap<>();
        Set<String> unavailableIds = new HashSet<>();
        for (int start = 0; start < ids.size(); start += TRADE_ID_BATCH_SIZE) {
            List<String> batch = ids.subList(start, Math.min(start + TRADE_ID_BATCH_SIZE, ids.size()));
            try {
                for (TradeDetails trade : tradeDetailsService.findModelsByTradeIds(batch)) {
                    if (trade == null || trade.getTradeId() == null) continue;
                    tradesById.put(trade.getTradeId(), trade);
                    if (trade.getStatus() == am.trade.models.enums.TradeStatus.OPEN) {
                        values.merge(trade.getTradeId(),
                                TradeProcessingServiceImpl.resolvePositionMarketOrCostValue(trade), BigDecimal::add);
                    }
                }
            } catch (Exception e) {
                unavailableIds.addAll(batch);
                log.warn("Could not refresh valuations for batch of {} trades", batch.size(), e);
            }
        }
        for (PortfolioModel portfolio : portfolios) {
            List<String> tradeIds = portfolio.getTradeIds();
            // A failed chunk leaves the ledger fallback intact for every affected portfolio.
            if (tradeIds != null && !tradeIds.isEmpty() && tradeIds.stream().noneMatch(unavailableIds::contains)
                    && tradeIds.stream().allMatch(id -> tradesById.containsKey(id)
                            && tradesById.get(id).getStatus() != null)) {
                BigDecimal total = tradeIds.stream().distinct()
                        .map(id -> values.getOrDefault(id, BigDecimal.ZERO))
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                boolean hasOpenTrade = tradeIds.stream().map(tradesById::get)
                        .anyMatch(t -> t.getStatus() == am.trade.models.enums.TradeStatus.OPEN);
                setTotalTrades(portfolio, (int) tradeIds.stream().distinct().count());
                setOpenPositions(portfolio, (int) tradeIds.stream().distinct().map(tradesById::get)
                        .filter(t -> t.getStatus() == am.trade.models.enums.TradeStatus.OPEN).count());
                if (total.signum() > 0 || !hasOpenTrade) {
                    applyRefreshedTotalValue(portfolio, total);
                }
            }
        }
    }

    private void applyRefreshedTotalValue(PortfolioModel portfolio, BigDecimal total) {
        PortfolioMetrics metrics = portfolio.getMetrics();
        BigDecimal existing = metrics != null ? metrics.getTotalValue() : null;
        if ((existing != null && existing.compareTo(total) == 0) || (total.signum() > 0 && existing != null && existing.signum() > 0
                && existing.subtract(total).abs().compareTo(BigDecimal.ONE) <= 0)) {
            return;
        }
        if (metrics == null) {
            metrics = PortfolioMetrics.builder().build();
            portfolio.setMetrics(metrics);
        }
        metrics.setTotalValue(total);
        try {
            portfolioService.updatePortfolioValueIfPresent(portfolio, total);
        } catch (Exception e) {
            log.warn("Could not persist refreshed totalValue for {}: {}", portfolio.getPortfolioId(), e.getMessage());
        }
    }

    private void setOpenPositions(PortfolioModel portfolio, int openPositions) {
        PortfolioMetrics metrics = portfolio.getMetrics();
        if (metrics == null) {
            metrics = PortfolioMetrics.builder().build();
            portfolio.setMetrics(metrics);
        }
        metrics.setOpenPositions(openPositions);
    }

    private void setTotalTrades(PortfolioModel portfolio, int totalTrades) {
        PortfolioMetrics metrics = portfolio.getMetrics();
        if (metrics == null) {
            metrics = PortfolioMetrics.builder().build();
            portfolio.setMetrics(metrics);
        }
        metrics.setTotalTrades(totalTrades);
    }

    /**
     * Dedup + demo naming so Trade UI never shows two identical broker cards
     * while the sidebar says Demo Portfolio.
     */
    List<PortfolioModel> normalizeOwnerPortfolios(List<PortfolioModel> raw, String ownerId, String personalDemoId) {
        if (raw == null || raw.isEmpty()) {
            return new ArrayList<>();
        }

        // Collapse same display name BEFORE renaming the shared demo UUID, otherwise
        // "Upstox" + demo-id-"Upstox" become "Upstox" + "Demo Portfolio" and both stay.
        List<PortfolioModel> byId = dedupeByPortfolioId(raw);
        List<PortfolioModel> collapsed = collapseSameNameDuplicates(byId);
        List<PortfolioModel> out = new ArrayList<>();
        for (PortfolioModel p : collapsed) {
            if (p == null) {
                continue;
            }
            if (isDemoPortfolioId(p.getPortfolioId())) {
                if (personalDemoId == null || personalDemoId.isBlank()) {
                    // Do not emit the shared template UUID as a user-visible book.
                    log.info("Dropping shared demo template id from owner list ownerId={}", ownerId);
                    continue;
                }
                out.add(cloneDemoPortfolio(p, ownerId, personalDemoId));
            } else {
                out.add(p);
            }
        }
        return out;
    }

    /**
     * Hide empty CDSL CAS residual shells from discovery cards (mirrors AccountsHub).
     * Valued residual books with trades still surface.
     */
    List<PortfolioModel> dropEmptyCdslAggregatorShells(List<PortfolioModel> portfolios) {
        if (portfolios == null || portfolios.isEmpty()) {
            return portfolios == null ? List.of() : portfolios;
        }
        List<PortfolioModel> out = new ArrayList<>();
        for (PortfolioModel p : portfolios) {
            if (p == null) {
                continue;
            }
            if (CdslAggregatorBooks.looksLikeCdslAggregator(p.getName(), null)
                    && CdslAggregatorBooks.isEmptyTradeShell(p)) {
                log.info("Hiding empty CDSL aggregator shell portfolioId={} name={}",
                        p.getPortfolioId(), p.getName());
                continue;
            }
            out.add(p);
        }
        return out;
    }

    private PortfolioModel tryInjectDemo(String ownerId, String personalId) {
        if (!isDemoConfigured()) {
            return null;
        }
        if (personalId == null || personalId.isBlank()) {
            log.info("No personal DEMO from am-portfolio for ownerId={} — skip inject", ownerId);
            return null;
        }
        try {
            Optional<PortfolioModel> demoPortfolio = portfolioService.findByPortfolioId(demoPortfolioId.trim());
            if (demoPortfolio.isPresent()) {
                PortfolioModel injected = cloneDemoPortfolio(demoPortfolio.get(), ownerId, personalId);
                try {
                    // Persist stub so later getPortfolioSummary(personalId) finds trade content.
                    // Dropped from owner list again when ensurePersonalDemoId returns null.
                    portfolioService.savePortfolio(injected);
                } catch (Exception persistEx) {
                    log.warn("Could not persist personal DEMO stub {}: {}",
                            personalId, persistEx.getMessage());
                }
                return injected;
            }
        } catch (Exception e) {
            log.warn("Failed to load demo portfolio {}: {}", demoPortfolioId, e.getMessage());
        }
        return null;
    }

    private List<PortfolioModel> dropDemoNamedRows(List<PortfolioModel> portfolios, String ownerId) {
        if (portfolios == null || portfolios.isEmpty()) {
            return portfolios == null ? List.of() : portfolios;
        }
        List<PortfolioModel> out = new ArrayList<>();
        for (PortfolioModel p : portfolios) {
            if (p == null) {
                continue;
            }
            if (isDemoNamed(p)) {
                log.info("Dropping Demo Portfolio stub {} for ownerId={} (real broker / ineligible)",
                        p.getPortfolioId(), ownerId);
                continue;
            }
            out.add(p);
        }
        return out;
    }

    private List<PortfolioModel> keepOnlyMatchingDemoId(List<PortfolioModel> portfolios, String personalDemoId) {
        if (portfolios == null || portfolios.isEmpty()) {
            return portfolios == null ? List.of() : portfolios;
        }
        List<PortfolioModel> out = new ArrayList<>();
        for (PortfolioModel p : portfolios) {
            if (p == null) {
                continue;
            }
            if (isDemoNamed(p)
                    && p.getPortfolioId() != null
                    && !personalDemoId.equalsIgnoreCase(p.getPortfolioId().trim())) {
                log.info("Dropping extra Demo Portfolio stub {} (keeping personal {})",
                        p.getPortfolioId(), personalDemoId);
                continue;
            }
            out.add(p);
        }
        return out;
    }

    private static boolean isDemoNamed(PortfolioModel p) {
        return p.getName() != null
                && DEMO_DISPLAY_NAME.equalsIgnoreCase(p.getName().trim());
    }

    /**
     * Shared template id lookups still return Demo-named content. Personal DEMO stubs are
     * persisted on inject so {@code findByPortfolioId(personalId)} succeeds afterward.
     */
    private PortfolioModel tryRemapPersonalDemoContent(String portfolioId) {
        if (!isDemoPortfolioId(portfolioId)) {
            return null;
        }
        try {
            Optional<PortfolioModel> shared = portfolioService.findByPortfolioId(demoPortfolioId.trim());
            return shared
                    .map(s -> cloneDemoPortfolio(s, s.getOwnerId(), portfolioId))
                    .orElse(null);
        } catch (Exception e) {
            log.warn("Failed to remap shared demo content for {}: {}", portfolioId, e.getMessage());
            return null;
        }
    }

    private List<PortfolioModel> dedupeByPortfolioId(List<PortfolioModel> raw) {
        Map<String, PortfolioModel> unique = new LinkedHashMap<>();
        for (PortfolioModel p : raw) {
            if (p == null) {
                continue;
            }
            String id = p.getPortfolioId();
            if (id == null || id.isBlank()) {
                // Keep nameless rows under a synthetic key so we do not drop them silently.
                unique.put("missing-" + unique.size() + "-" + Objects.toString(p.getName(), ""), p);
                continue;
            }
            String key = id.trim().toLowerCase(Locale.ROOT);
            PortfolioModel existing = unique.get(key);
            if (existing == null || prefer(p, existing) == p) {
                unique.put(key, p);
            }
        }
        return new ArrayList<>(unique.values());
    }

    /**
     * Drop shared-demo UUID rows that collide with a real broker name.
     * Distinct non-demo portfolios with the same display name are kept (display name ≠ identity).
     * Kafka consumer remaps same-name upserts to avoid creating new UUID duplicates.
     */
    private List<PortfolioModel> collapseSameNameDuplicates(List<PortfolioModel> portfolios) {
        java.util.Set<String> realNameKeys = new java.util.HashSet<>();
        for (PortfolioModel p : portfolios) {
            if (p == null || isDemoPortfolioId(p.getPortfolioId())) {
                continue;
            }
            if (p.getName() != null && !p.getName().isBlank()) {
                realNameKeys.add(p.getName().trim().toLowerCase(Locale.ROOT));
            }
        }

        List<PortfolioModel> out = new ArrayList<>();
        for (PortfolioModel p : portfolios) {
            if (p == null) {
                continue;
            }
            if (isDemoPortfolioId(p.getPortfolioId())
                    && p.getName() != null
                    && !p.getName().isBlank()
                    && realNameKeys.contains(p.getName().trim().toLowerCase(Locale.ROOT))) {
                log.info("Dropping demo-id portfolio colliding with real name='{}' id={}",
                        p.getName(), p.getPortfolioId());
                continue;
            }
            out.add(p);
        }
        return out;
    }

    private PortfolioModel prefer(PortfolioModel a, PortfolioModel b) {
        // Prefer real broker rows over the shared demo UUID when names collide.
        if (isDemoPortfolioId(a.getPortfolioId()) && !isDemoPortfolioId(b.getPortfolioId())) {
            return b;
        }
        if (isDemoPortfolioId(b.getPortfolioId()) && !isDemoPortfolioId(a.getPortfolioId())) {
            return a;
        }
        if (a.getLastUpdatedDate() != null && b.getLastUpdatedDate() != null
                && !a.getLastUpdatedDate().equals(b.getLastUpdatedDate())) {
            return a.getLastUpdatedDate().isAfter(b.getLastUpdatedDate()) ? a : b;
        }
        int tradesA = a.getTradeIds() == null ? 0 : a.getTradeIds().size();
        int tradesB = b.getTradeIds() == null ? 0 : b.getTradeIds().size();
        if (tradesA != tradesB) {
            return tradesA > tradesB ? a : b;
        }
        return a;
    }

    private boolean isDemoConfigured() {
        return demoPortfolioId != null && !demoPortfolioId.isBlank();
    }

    private boolean isDemoPortfolioId(String portfolioId) {
        return isDemoConfigured()
                && portfolioId != null
                && demoPortfolioId.trim().equalsIgnoreCase(portfolioId.trim());
    }

    private PortfolioModel cloneDemoPortfolio(PortfolioModel source, String newOwnerId) {
        return cloneDemoPortfolio(source, newOwnerId, source.getPortfolioId());
    }

    private PortfolioModel cloneDemoPortfolio(PortfolioModel source, String newOwnerId, String portfolioId) {
        return PortfolioModel.builder()
            .portfolioId(portfolioId)
            .name(DEMO_DISPLAY_NAME)
            .description(source.getDescription())
            .ownerId(newOwnerId)
            .active(source.isActive())
            .currency(source.getCurrency())
            .initialCapital(source.getInitialCapital())
            .currentCapital(source.getCurrentCapital())
            .createdDate(source.getCreatedDate())
            .lastUpdatedDate(source.getLastUpdatedDate())
            .metrics(source.getMetrics())
            .tradeIds(source.getTradeIds())
            .assetAllocations(source.getAssetAllocations())
            .build();
    }
}
