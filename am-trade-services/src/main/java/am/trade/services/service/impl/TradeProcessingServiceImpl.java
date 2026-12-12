package am.trade.services.service.impl;

import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.ExecutionInfo;
import am.trade.common.models.PortfolioMetrics;
import am.trade.common.models.PortfolioModel;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import am.trade.common.models.TradeModel;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.models.enums.TradeType;
import am.trade.services.metrics.TradeBusinessMetrics;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.TradeProcessingService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.Observation;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.aggregation.AggregationUpdate;
import org.springframework.data.mongodb.core.aggregation.ArithmeticOperators;
import org.springframework.data.mongodb.core.aggregation.ConditionalOperators;
import org.springframework.data.mongodb.core.aggregation.SetOperation;
import am.trade.persistence.entity.PortfolioEntity;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Implementation of TradeProcessingService that processes trade executions into complete trades
 * with proper handling of long/short positions, average pricing, and square-offs
 */
@Service
@Slf4j
public class TradeProcessingServiceImpl implements TradeProcessingService {

    private final TradeDetailsService tradeDetailsService;
    private final PortfolioPersistenceService portfolioPersistenceService;
    private final TradeBusinessMetrics tradeBusinessMetrics;
    private final ObservationRegistry observationRegistry;
    private final MongoTemplate mongoTemplate;

    public TradeProcessingServiceImpl(
            TradeDetailsService tradeDetailsService,
            PortfolioPersistenceService portfolioPersistenceService,
            TradeBusinessMetrics tradeBusinessMetrics,
            ObservationRegistry observationRegistry,
            MongoTemplate mongoTemplate) {
        this.tradeDetailsService = tradeDetailsService;
        this.portfolioPersistenceService = portfolioPersistenceService;
        this.tradeBusinessMetrics = tradeBusinessMetrics;
        this.observationRegistry = observationRegistry;
        this.mongoTemplate = mongoTemplate;
    }

    private static final int DECIMAL_SCALE = 4;
    private static final RoundingMode ROUNDING_MODE = RoundingMode.HALF_UP;
    
    /**
     * Converts InstrumentInfo from TradeModel to standalone InstrumentInfo class
     * 
     * @param modelInstrumentInfo The instrument info from TradeModel
     * @return Converted InstrumentInfo object
     */
    private am.trade.common.models.InstrumentInfo convertToInstrumentInfo(am.trade.common.models.InstrumentInfo modelInstrumentInfo) {
        // Since the source and target are the exact same class, and it's used purely for data transfer,
        // we return the reference directly rather than performing a manual, redundant field-by-field copy.
        return modelInstrumentInfo;
    }

    @Override
    public void processTradeDetails(List<String> tradeIds, String portfolioId, String userId) {
        if (tradeIds == null || tradeIds.isEmpty()) {
            return;
        }

        // Relying on am-observability-lib zero-config for HTTP/MongoDB tracing; no custom spans needed.
        try {
            // Check if portfolio already exists
            Optional<PortfolioModel> existingPortfolio = portfolioPersistenceService.findByPortfolioId(portfolioId);

            Set<String> uniqueTradeIds = new HashSet<>();

            if (existingPortfolio.isPresent()) {
                // Combine existing trades with new ones
                List<String> existingTrades = existingPortfolio.get().getTradeIds();
                if (existingTrades != null && !existingTrades.isEmpty()) {
                    log.info("Combining {} existing trades with {} new trades for portfolio {}",
                            existingTrades.size(), tradeIds.size(), portfolioId);
                    // Portfolio tradeIds can outlive deleted/replaced import cycles. Keep
                    // only IDs that still resolve to an owned trade record.
                    List<TradeDetails> existingDetails = tradeDetailsService.findModelsByTradeIds(existingTrades);
                    if (existingDetails != null) {
                        existingDetails.stream()
                                .filter(Objects::nonNull)
                                .map(TradeDetails::getTradeId)
                                .filter(Objects::nonNull)
                                .forEach(uniqueTradeIds::add);
                    }
                }
            }

            // Add all new trades to the set (duplicates will be automatically eliminated)
            uniqueTradeIds.addAll(tradeIds);

            log.info("After removing duplicates: {} unique trades for portfolio {}",
                    uniqueTradeIds.size(), portfolioId);

            // Convert back to list for further processing
            List<String> allTradeIds = new ArrayList<>(uniqueTradeIds);

            processTradeDetailsAndGetPortfolio(allTradeIds, portfolioId, userId);
            tradeBusinessMetrics.recordTradeProcessed("success", "unknown");
        } catch (Exception e) {
            tradeBusinessMetrics.recordTradeProcessed("failure", "unknown");
            throw e;
        }
    }

    @Override
    public void processTradeDetailsWithObjects(List<TradeDetails> trades, String portfolioId, String userId) {
        if (trades == null || trades.isEmpty()) {
            return;
        }
        
        List<String> newTradeIds = trades.stream().map(TradeDetails::getTradeId).collect(Collectors.toList());
        
        Optional<PortfolioModel> existingPortfolio = portfolioPersistenceService.findByPortfolioId(portfolioId);
        Set<String> uniqueTradeIds = new HashSet<>();
        
        if (existingPortfolio.isPresent()) {
            List<String> existingTrades = existingPortfolio.get().getTradeIds();
            if (existingTrades != null && !existingTrades.isEmpty()) {
                uniqueTradeIds.addAll(existingTrades);
            }
        }
        
        uniqueTradeIds.addAll(newTradeIds);
        List<String> allTradeIds = new ArrayList<>(uniqueTradeIds);
        
        processTradeDetailsAndGetPortfolio(allTradeIds, portfolioId, userId);
    }

    @Override
    @org.springframework.scheduling.annotation.Async
    public void applyTradesDelta(List<TradeDetails> trades, String portfolioId, String userId) {
        if (trades == null || trades.isEmpty()) {
            return;
        }
        try {
            applyTradeChanges(portfolioId, List.of(), trades, null);
        } catch (Exception e) {
            log.error("Error applying trades delta asynchronously for portfolio {}", portfolioId, e);
        }
    }

    @Override
    @org.springframework.scheduling.annotation.Async
    public void applyTradeUpdateDelta(TradeDetails oldTrade, TradeDetails newTrade, String portfolioId, String userId) {
        if (newTrade == null) {
            return;
        }
        try {
            applyTradeChanges(portfolioId, oldTrade == null ? List.of() : List.of(oldTrade), List.of(newTrade), null);
        } catch (Exception e) {
            log.error("Error applying trade update delta asynchronously for portfolio {}", portfolioId, e);
        }
    }

    @Override
    public void applyOmsSellTradeChanges(
            String portfolioId, List<TradeDetails> before, List<TradeDetails> after, long revision) {
        applyTradeChanges(portfolioId, before, after, revision);
    }

    private void applyTradeChanges(
            String portfolioId, List<TradeDetails> before, List<TradeDetails> after, Long sellRevision) {
        var counts = new java.util.EnumMap<TradeStatus, Integer>(TradeStatus.class);
        before.forEach(trade -> counts.merge(trade.getStatus(), -1, Integer::sum));
        after.forEach(trade -> counts.merge(trade.getStatus(), 1, Integer::sum));
        applyAtomicPortfolioUpdate(
                portfolioId, after.size() - before.size(),
                counts.getOrDefault(TradeStatus.WIN, 0), counts.getOrDefault(TradeStatus.LOSS, 0),
                counts.getOrDefault(TradeStatus.BREAK_EVEN, 0), counts.getOrDefault(TradeStatus.OPEN, 0),
                sumProfitLoss(after, TradeStatus.WIN).subtract(sumProfitLoss(before, TradeStatus.WIN)),
                sumProfitLoss(after, TradeStatus.LOSS).subtract(sumProfitLoss(before, TradeStatus.LOSS)), sellRevision);
    }

    private static BigDecimal sumProfitLoss(List<TradeDetails> trades, TradeStatus status) {
        return trades.stream()
                .filter(trade -> trade.getStatus() == status && trade.getMetrics() != null)
                .map(trade -> trade.getMetrics().getProfitLoss())
                .filter(java.util.Objects::nonNull)
                .map(pnl -> status == TradeStatus.LOSS ? pnl.abs() : pnl)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * Atomically updates portfolio metrics using a MongoDB aggregation pipeline update.
     * <p>
     * This is a single-roundtrip, race-condition-free write. All counter increments and
     * derived field calculations (netProfitLoss, winRate, lossRate, netProfitLossPercentage)
     * happen inside MongoDB in one atomic operation — no read required.
     * </p>
     */
    private void applyAtomicPortfolioUpdate(
            String portfolioId,
            int totalTradesDelta,
            int winningDelta, int losingDelta, int breakEvenDelta, int openDelta,
            BigDecimal profitDelta, BigDecimal lossDelta, Long sellRevision) {

        // Older BigDecimal fields written by the mapper can be BSON strings.
        String totalProfit = decimalOrZero("$metrics.totalProfit");
        String totalLoss = decimalOrZero("$metrics.totalLoss");
        String currentCapital = decimalOrZero("$currentCapital");
        // Use $ifNull throughout so the pipeline is safe even if metrics sub-document
        // or any of its fields are missing (first-time population).
        AggregationUpdate update = AggregationUpdate.update()
            // Stage 1: increment the raw counters and money fields atomically
            .set(SetOperation.set("metrics").toValue(
                org.bson.Document.parse(
                    "{ $mergeObjects: [ { totalTrades: 0, winningTrades: 0, losingTrades: 0," +
                    "  breakEvenTrades: 0, openPositions: 0, totalProfit: 0, totalLoss: 0," +
                    "  netProfitLoss: 0, netProfitLossPercentage: 0, winRate: 0, lossRate: 0 }," +
                    "  { $ifNull: ['$metrics', {}] }," +
                    "  {" +
                    "    totalTrades:    { $add: [{ $ifNull: ['$metrics.totalTrades',   0] }, " + totalTradesDelta + "] }," +
                    "    winningTrades:  { $add: [{ $ifNull: ['$metrics.winningTrades', 0] }, " + winningDelta     + "] }," +
                    "    losingTrades:   { $add: [{ $ifNull: ['$metrics.losingTrades',  0] }, " + losingDelta      + "] }," +
                    "    breakEvenTrades:{ $add: [{ $ifNull: ['$metrics.breakEvenTrades',0]}, " + breakEvenDelta   + "] }," +
                    "    openPositions:  { $add: [{ $ifNull: ['$metrics.openPositions', 0] }, " + openDelta        + "] }," +
                    "    totalProfit:    { $add: [" + totalProfit + ", { $toDecimal: '" + profitDelta.toPlainString() + "' }] }," +
                    "    totalLoss:      { $add: [" + totalLoss + ", { $toDecimal: '" + lossDelta.toPlainString() + "' }] }" +
                    "  }" +
                    "] }"
                )
            ))
            // Stage 2: derive netProfitLoss from the counters written in Stage 1
            .set(SetOperation.set("metrics.netProfitLoss").toValue(
                org.bson.Document.parse(
                    "{ $subtract: ['$metrics.totalProfit', '$metrics.totalLoss'] }"
                )
            ))
            // Stage 3: derive netProfitLossPercentage (guard against zero capital)
            .set(SetOperation.set("metrics.netProfitLossPercentage").toValue(
                org.bson.Document.parse(
                    "{ $cond: { if: { $gt: [" + currentCapital + ", 0] }," +
                    "  then: { $multiply: [{ $divide: ['$metrics.netProfitLoss', " + currentCapital + "] }, 100] }," +
                    "  else: 0 } }"
                )
            ))
            // Stage 4: derive winRate and lossRate (guard against zero closed-trades denominator)
            .set(SetOperation.set("metrics.winRate").toValue(
                org.bson.Document.parse(
                    "{ $cond: { if: { $gt: [{ $add: ['$metrics.winningTrades','$metrics.losingTrades','$metrics.breakEvenTrades'] }, 0] }," +
                    "  then: { $multiply: [{ $divide: ['$metrics.winningTrades'," +
                    "    { $add: ['$metrics.winningTrades','$metrics.losingTrades','$metrics.breakEvenTrades'] }] }, 100] }," +
                    "  else: 0 } }"
                )
            ))
            .set(SetOperation.set("metrics.lossRate").toValue(
                org.bson.Document.parse(
                    "{ $cond: { if: { $gt: [{ $add: ['$metrics.winningTrades','$metrics.losingTrades','$metrics.breakEvenTrades'] }, 0] }," +
                    "  then: { $multiply: [{ $divide: ['$metrics.losingTrades'," +
                    "    { $add: ['$metrics.winningTrades','$metrics.losingTrades','$metrics.breakEvenTrades'] }] }, 100] }," +
                    "  else: 0 } }"
                )
            ))
            .set(SetOperation.set("lastUpdatedDate").toValue(LocalDateTime.now()));

        Criteria criteria = Criteria.where("portfolioId").is(portfolioId);
        if (sellRevision != null) {
            criteria.orOperator(Criteria.where("omsSellRevision").exists(false),
                    Criteria.where("omsSellRevision").lt(sellRevision));
            update.set(SetOperation.set("omsSellRevision").toValue(sellRevision));
        }
        mongoTemplate.updateFirst(Query.query(criteria), update, PortfolioEntity.class);
    }

    private static String decimalOrZero(String field) {
        return "{ $convert: { input: '" + field + "', to: 'decimal', onNull: 0 } }";
    }

    private PortfolioModel processTradeDetailsAndGetPortfolio(List<String> tradeIds, String portfolioId, String userId) {

        // Calculate portfolio-level metrics
        PortfolioMetrics portfolioMetrics = calculatePortfolioMetrics(tradeIds);
        
        // Check if portfolio already exists
        Optional<PortfolioModel> existingPortfolio = portfolioPersistenceService.findByPortfolioId(portfolioId);
        
        PortfolioModel portfolioModel;
        
        if (existingPortfolio.isPresent()) {
            // Update existing portfolio
            log.info("Updating existing portfolio with ID: {}", portfolioId);
            portfolioModel = existingPortfolio.get();
            
            // Update metrics and trades
            portfolioModel.setMetrics(portfolioMetrics);
            portfolioModel.setTradeIds(tradeIds);
            portfolioModel.setLastUpdatedDate(LocalDateTime.now());
        } else {
            // Create new portfolio
            log.info("Creating new portfolio with ID: {}", portfolioId);
            portfolioModel = PortfolioModel.builder()
                .portfolioId(portfolioId)
                .ownerId(userId)
                .name(portfolioId)
                .description("Auto-generated portfolio from trades")
                .active(true)
                .createdDate(LocalDateTime.now())
                .lastUpdatedDate(LocalDateTime.now())
                .tradeIds(tradeIds)
                .metrics(portfolioMetrics)
                .build();
        }
        
        // Save the portfolio model to the database
        portfolioModel = portfolioPersistenceService.savePortfolio(portfolioModel);

        return portfolioModel;
    }
    
    /**
     * Calculate portfolio-level metrics from trade details
     */
    private PortfolioMetrics calculatePortfolioMetrics(List<String> tradeIds) {
        List<TradeDetails> tradeDetails = tradeDetailsService.findModelsByTradeIds(tradeIds);

        // ----------------------------------------------------------------
        // STEP 1: Recalculate and persist P&L metrics for every CLOSED trade
        // (WIN / LOSS / BREAK_EVEN) using the trade's own entryInfo + exitInfo.
        // This guarantees that the TradeDetails document in MongoDB always holds
        // the real P&L, so the UI can display it directly.
        // OPEN trades are skipped — we have no live market price here, so
        // storing zeros would overwrite any unrealized P&L already set.
        // ----------------------------------------------------------------
        List<TradeDetails> tradesToUpdate = new java.util.ArrayList<>();
        for (TradeDetails trade : tradeDetails) {
            boolean isClosed = trade.getStatus() == TradeStatus.WIN
                            || trade.getStatus() == TradeStatus.LOSS
                            || trade.getStatus() == TradeStatus.BREAK_EVEN;

            if (isClosed && trade.getEntryInfo() != null && trade.getExitInfo() != null) {
                TradeMetrics freshMetrics = calculateTradeMetrics(
                    trade.getEntryInfo(),
                    trade.getExitInfo(),
                    trade.getTradePositionType()
                );
                if (freshMetrics != null) {
                    trade.setMetrics(freshMetrics);
                    tradesToUpdate.add(trade);
                    log.info("Recalculated metrics for {} trade {}: P&L={}, P&L%={}",
                        trade.getStatus(),
                        trade.getTradeId(),
                        freshMetrics.getProfitLoss(),
                        freshMetrics.getProfitLossPercentage());
                } else {
                    log.warn("Skipped metric recalculation for incomplete {} trade {} (missing entry/exit price or quantity)",
                        trade.getStatus(),
                        trade.getTradeId());
                }
            }
        }
        
        if (!tradesToUpdate.isEmpty()) {
            tradeDetailsService.saveAllTradeDetails(tradesToUpdate);
        }

        // Initialize counters and accumulators
        int totalTrades = tradeIds.size();
        int winningTrades = 0;
        int losingTrades = 0;
        int breakEvenTrades = 0;
        int openPositions = 0;
        
        BigDecimal totalProfit = BigDecimal.ZERO;
        BigDecimal totalLoss = BigDecimal.ZERO;
        BigDecimal totalValue = BigDecimal.ZERO;
        BigDecimal totalTradeCapital = BigDecimal.ZERO;
        
        // Process each trade to calculate portfolio metrics
        for (TradeDetails trade : tradeDetails) {
            // Count trades by status
            switch (trade.getStatus()) {
                case WIN:
                    winningTrades++;
                    if (trade.getMetrics() != null && trade.getMetrics().getProfitLoss() != null) {
                        totalProfit = totalProfit.add(trade.getMetrics().getProfitLoss());
                    }
                    break;
                case LOSS:
                    losingTrades++;
                    if (trade.getMetrics() != null && trade.getMetrics().getProfitLoss() != null) {
                        totalLoss = totalLoss.add(trade.getMetrics().getProfitLoss().abs());
                    }
                    break;
                case BREAK_EVEN:
                    breakEvenTrades++;
                    break;
                case OPEN:
                    openPositions++;
                    break;
            }
            
            // Position value: prefer cost basis; when unknown (email demat) use live or import mark.
            BigDecimal positionValue = resolvePositionMarketOrCostValue(trade);
            totalTradeCapital = totalTradeCapital.add(positionValue);
            if (trade.getStatus() == TradeStatus.OPEN) {
                totalValue = totalValue.add(positionValue);
            }
        }
        
        // Calculate win rate and loss rate
        BigDecimal winRate = BigDecimal.ZERO;
        BigDecimal lossRate = BigDecimal.ZERO;
        int closedTrades = winningTrades + losingTrades + breakEvenTrades;
        
        if (closedTrades > 0) {
            winRate = BigDecimal.valueOf(winningTrades)
                    .divide(BigDecimal.valueOf(closedTrades), DECIMAL_SCALE, ROUNDING_MODE)
                    .multiply(BigDecimal.valueOf(100));
            
            lossRate = BigDecimal.valueOf(losingTrades)
                    .divide(BigDecimal.valueOf(closedTrades), DECIMAL_SCALE, ROUNDING_MODE)
                    .multiply(BigDecimal.valueOf(100));
        }
        
        // Calculate profit factor
        BigDecimal profitFactor = totalLoss.compareTo(BigDecimal.ZERO) > 0
                ? totalProfit.divide(totalLoss, DECIMAL_SCALE, ROUNDING_MODE)
                : totalProfit.compareTo(BigDecimal.ZERO) > 0 ? BigDecimal.valueOf(999) : BigDecimal.ONE;
        
        // Calculate net profit/loss
        BigDecimal netProfitLoss = totalProfit.subtract(totalLoss);
        
        // Calculate net profit/loss percentage
        BigDecimal netProfitLossPercentage = totalTradeCapital.signum() > 0
                ? netProfitLoss.divide(totalTradeCapital, DECIMAL_SCALE, ROUNDING_MODE).multiply(BigDecimal.valueOf(100))
                : BigDecimal.ZERO;
        
        // Calculate expectancy
        BigDecimal expectancy = closedTrades > 0
                ? netProfitLoss.divide(BigDecimal.valueOf(closedTrades), DECIMAL_SCALE, ROUNDING_MODE)
                : BigDecimal.ZERO;
        
        // Build and return portfolio metrics
        return PortfolioMetrics.builder()
                .totalTrades(totalTrades)
                .winningTrades(winningTrades)
                .losingTrades(losingTrades)
                .breakEvenTrades(breakEvenTrades)
                .openPositions(openPositions)
                .winRate(winRate)
                .lossRate(lossRate)
                .profitFactor(profitFactor)
                .expectancy(expectancy)
                .totalValue(totalValue)
                .totalProfit(totalProfit)
                .totalLoss(totalLoss)
                .netProfitLoss(netProfitLoss)
                .netProfitLossPercentage(netProfitLossPercentage)
                .build();
    }

    @Override
    public List<TradeDetails> processTradeModels(List<TradeModel> trades, String portfolioId, String userId) {
        if (trades == null || trades.isEmpty()) {
            return new ArrayList<>();
        }

        // Measure total processing time for the Grafana trade_processing_duration_seconds panel.
        long startNanos = System.nanoTime();
        try {
            // Group trades by symbol to handle multiple securities
            Map<String, List<TradeModel>> tradesBySymbol = trades.stream()
                    .filter(trade -> trade.getInstrumentInfo() != null && trade.getInstrumentInfo().getSymbol() != null)
                    .collect(Collectors.groupingBy(trade -> trade.getInstrumentInfo().getSymbol()));

            // Process each group of trades separately
            List<TradeDetails> result = new ArrayList<>();
            for (Map.Entry<String, List<TradeModel>> entry : tradesBySymbol.entrySet()) {
                String symbol = entry.getKey();
                List<TradeModel> symbolTrades = entry.getValue();

                // Sort trades by execution time (nulls last)
                List<TradeModel> sortedTrades = symbolTrades.stream()
                        .sorted(Comparator.comparing(
                                trade -> trade.getBasicInfo() != null ? trade.getBasicInfo().getOrderExecutionTime() : null,
                                Comparator.nullsLast(Comparator.naturalOrder())))
                        .collect(Collectors.toList());

                if (sortedTrades.isEmpty()) {
                    continue;
                }

                // Identify separate trade cycles (buy-sell cycles) within the same symbol
                List<List<TradeModel>> tradeCycles = Observation.createNotStarted("trade.cycle.identification", observationRegistry)
                        .contextualName("identifyTradeCycles")
                        .observe(() -> identifyTradeCycles(sortedTrades));

                // Process each trade cycle separately
                for (List<TradeModel> tradeCycle : tradeCycles) {
                    if (tradeCycle.isEmpty()) {
                        continue;
                    }

                    // Get the first trade to determine if it's a LONG or SHORT position
                    TradeModel firstTrade = tradeCycle.get(0);
                    TradePositionType tradePositionType = determineTradeType(firstTrade);

                    // Process the trades to build entry and exit information.
                    EntryExitInfo entryInfo = Observation.createNotStarted("trade.cycle.entry_info", observationRegistry)
                            .contextualName("calculateEntryInfo")
                            .observe(() -> calculateEntryInfo(tradeCycle, tradePositionType));
                            
                    EntryExitInfo exitInfo = Observation.createNotStarted("trade.cycle.exit_info", observationRegistry)
                            .contextualName("calculateExitInfo")
                            .observe(() -> calculateExitInfo(tradeCycle, tradePositionType));

                    // Calculate trade metrics
                    TradeMetrics metrics = calculateTradeMetrics(entryInfo, exitInfo, tradePositionType);

                    // Determine trade status
                    TradeStatus status = determineTradeStatus(entryInfo, exitInfo, metrics);

                    // Build the complete trade model
                    TradeDetails tradeDetails = TradeDetails.builder()
                            .tradeId(stableCycleId(portfolioId, symbol, tradePositionType, tradeCycle))
                            .portfolioId(portfolioId)
                            .userId(userId)
                            .symbol(symbol)
                            .instrumentInfo(convertToInstrumentInfo(firstTrade.getInstrumentInfo()))
                            .tradePositionType(tradePositionType)
                            .status(status)
                            .entryInfo(entryInfo)
                            .exitInfo(exitInfo)
                            .metrics(metrics)
                            .tradeExecutions(tradeCycle)
                            .build();

                    result.add(tradeDetails);

                    // Record one counter per completed trade, tagged by position type and status.
                    tradeBusinessMetrics.recordTradeProcessed(
                            "success",
                            tradePositionType != null ? tradePositionType.name() : "unknown");
                }
            }

            return result;
        } catch (Exception e) {
            // Record failure counter so Grafana shows failure rate, not just absence of successes.
            tradeBusinessMetrics.recordTradeProcessed("failure", "unknown");
            throw e;
        } finally {
            // Always record duration — even on failure — so latency percentiles are never skewed.
            tradeBusinessMetrics.recordProcessingDuration(System.nanoTime() - startNanos);
        }
    }



    @Override
    public TradeDetails getCurrentPosition(String symbol, String portfolioId) {
        log.info("Getting current open position for symbol {} in portfolio {}", symbol, portfolioId);
        
        List<TradeDetails> trades = tradeDetailsService.findModelsBySymbol(symbol);
        
        if (trades == null || trades.isEmpty()) {
            return null;
        }
        
        return trades.stream()
                .filter(t -> portfolioId.equals(t.getPortfolioId()))
                .filter(t -> TradeStatus.OPEN.equals(t.getStatus()))
                .findFirst()
                .orElse(null);
    }
    
    /**
     * Determine if the trade is LONG or SHORT based on the first trade
     * If first trade is BUY, it's a LONG position
     * If first trade is SELL, it's a SHORT position
     */
    private TradePositionType determineTradeType(TradeModel firstTrade) {
        TradeType tradeType = firstTrade.getBasicInfo().getTradeType();
        
        // If the first trade is a BUY, it's a LONG position
        // If the first trade is a SELL, it's a SHORT position
        if (TradeType.BUY.equals(tradeType)) {
            return TradePositionType.LONG;
        } else {
            return TradePositionType.SHORT;
        }
    }
    
    /**
     * Extract the symbol from the trades
     */
    private String extractSymbol(List<TradeModel> trades) {
        // For simplicity, we'll use the symbol from the first trade
        // In a real implementation, you might want to validate that all trades have the same symbol
        return trades.get(0).getInstrumentInfo().getSymbol();
    }
    
    /**
     * Calculate entry information based on the trade type and trades
     */
    private EntryExitInfo calculateEntryInfo(List<TradeModel> trades, TradePositionType tradePositionType) {
        List<TradeModel> entryTrades = new ArrayList<>();
        
        // For LONG positions, entry trades are BUY orders
        // For SHORT positions, entry trades are SELL orders
        for (TradeModel trade : trades) {
            TradeType tradeExecutionType = trade.getBasicInfo().getTradeType();
            
            if ((tradePositionType == TradePositionType.LONG && tradeExecutionType == TradeType.BUY) ||
                (tradePositionType == TradePositionType.SHORT && tradeExecutionType == TradeType.SELL)) {
                entryTrades.add(trade);
            }
        }
        
        if (entryTrades.isEmpty()) {
            return null;
        }
        
        // Calculate average entry price and total quantity
        BigDecimal totalQuantity = BigDecimal.ZERO;
        BigDecimal weightedPriceSum = BigDecimal.ZERO;
        BigDecimal totalValue = BigDecimal.ZERO;
        BigDecimal totalFees = BigDecimal.ZERO;
        LocalDateTime firstEntryTime = entryTrades.get(0).getBasicInfo().getOrderExecutionTime();
        
        for (TradeModel trade : entryTrades) {
            BigDecimal quantity = BigDecimal.valueOf(trade.getExecutionInfo().getQuantity());
            BigDecimal price = trade.getExecutionInfo().getPrice();
            if (price == null) {
                price = BigDecimal.ZERO;
            }
            
            totalQuantity = totalQuantity.add(quantity);
            weightedPriceSum = weightedPriceSum.add(price.multiply(quantity));
            
            // Calculate trade value
            BigDecimal tradeValue = price.multiply(quantity);
            totalValue = totalValue.add(tradeValue);
            
            // Sum up fees if available
            if (trade.getCharges() != null && trade.getCharges().getTotalTaxes() != null) {
                totalFees = totalFees.add(trade.getCharges().getTotalTaxes());
            }
        }
        
        // Calculate average entry price
        BigDecimal averageEntryPrice = totalQuantity.compareTo(BigDecimal.ZERO) > 0 
                ? weightedPriceSum.divide(totalQuantity, DECIMAL_SCALE, ROUNDING_MODE)
                : BigDecimal.ZERO;
        
        return EntryExitInfo.builder()
                .timestamp(firstEntryTime)
                .price(averageEntryPrice)
                .quantity(totalQuantity.intValue())
                .totalValue(totalValue)
                .fees(totalFees)
                .build();
    }
    
    /**
     * Calculate exit information based on the trade type and trades
     */
    private EntryExitInfo calculateExitInfo(List<TradeModel> trades, TradePositionType tradePositionType) {
        List<TradeModel> exitTrades = new ArrayList<>();
        
        // For LONG positions, exit trades are SELL orders
        // For SHORT positions, exit trades are BUY orders
        for (TradeModel trade : trades) {
            TradeType tradeExecutionType = trade.getBasicInfo().getTradeType();
            
            if ((tradePositionType == TradePositionType.LONG && tradeExecutionType == TradeType.SELL) ||
                (tradePositionType == TradePositionType.SHORT && tradeExecutionType == TradeType.BUY)) {
                exitTrades.add(trade);
            }
        }
        
        if (exitTrades.isEmpty()) {
            return null; // Position is still open
        }
        
        // Calculate average exit price and total quantity
        BigDecimal totalQuantity = BigDecimal.ZERO;
        BigDecimal weightedPriceSum = BigDecimal.ZERO;
        BigDecimal totalValue = BigDecimal.ZERO;
        BigDecimal totalFees = BigDecimal.ZERO;
        LocalDateTime lastExitTime = exitTrades.get(exitTrades.size() - 1).getBasicInfo().getOrderExecutionTime();
        
        for (TradeModel trade : exitTrades) {
            BigDecimal quantity = BigDecimal.valueOf(trade.getExecutionInfo().getQuantity());
            BigDecimal price = trade.getExecutionInfo().getPrice();
            if (price == null) {
                price = BigDecimal.ZERO;
            }
            
            totalQuantity = totalQuantity.add(quantity);
            weightedPriceSum = weightedPriceSum.add(price.multiply(quantity));
            
            // Calculate trade value
            BigDecimal tradeValue = price.multiply(quantity);
            totalValue = totalValue.add(tradeValue);
            
            // Sum up fees if available
            if (trade.getCharges() != null && trade.getCharges().getTotalTaxes() != null) {
                totalFees = totalFees.add(trade.getCharges().getTotalTaxes());
            }
        }
        
        // Calculate average exit price
        BigDecimal averageExitPrice = totalQuantity.compareTo(BigDecimal.ZERO) > 0 
                ? weightedPriceSum.divide(totalQuantity, DECIMAL_SCALE, ROUNDING_MODE)
                : BigDecimal.ZERO;
        
        return EntryExitInfo.builder()
                .timestamp(lastExitTime)
                .price(averageExitPrice)
                .quantity(totalQuantity.intValue())
                .totalValue(totalValue)
                .fees(totalFees)
                .build();
    }
    
    /**
     * Calculate trade metrics based on entry and exit information.
     * Returns null when entry or exit is missing (unsold/open positions must not
     * carry a synthetic 0 realized P&L that distorts win rate and averages).
     */
    private TradeMetrics calculateTradeMetrics(
        EntryExitInfo entryInfo,
        EntryExitInfo exitInfo,
        TradePositionType tradePositionType) {
        return computeRealizedTradeMetrics(entryInfo, exitInfo, tradePositionType);
    }

    /** Rebuilds realized metrics from the recorded exit for analytics. */
    public static TradeDetails populateRealizedTradeMetrics(TradeDetails trade) {
        if (trade == null || !trade.isClosedRealizedTrade()) {
            return trade;
        }
        TradeMetrics computed = computeRealizedTradeMetrics(
                trade.getEntryInfo(), trade.getExitInfo(), trade.getTradePositionType());
        trade.setMetrics(computed);
        if (computed != null && trade.getStatus() != TradeStatus.OPEN) {
            int sign = computed.getProfitLoss().signum();
            trade.setStatus(sign > 0 ? TradeStatus.WIN : sign < 0 ? TradeStatus.LOSS : TradeStatus.BREAK_EVEN);
        }
        return trade;
    }

    /**
     * Authoritative server-side calculation of realized P&amp;L, return %, and holding time
     * for closed trades. Returns {@code null} for open/unsold positions.
     */
    public static TradeMetrics computeRealizedTradeMetrics(
            EntryExitInfo entryInfo,
            EntryExitInfo exitInfo,
            TradePositionType tradePositionType) {

        if (entryInfo == null || exitInfo == null
                || entryInfo.getPrice() == null || exitInfo.getPrice() == null) {
            return null;
        }

        int entryQty = entryInfo.getQuantity() != null ? entryInfo.getQuantity() : 0;
        int exitQty = exitInfo.getQuantity() != null ? exitInfo.getQuantity() : 0;
        int realizedQty = exitQty > 0
                ? (entryQty > 0 ? Math.min(exitQty, entryQty) : exitQty)
                : entryQty;
        if (realizedQty <= 0) {
            return null;
        }

        BigDecimal qtyBd = BigDecimal.valueOf(realizedQty);
        BigDecimal profitLoss;
        if (tradePositionType == TradePositionType.SHORT) {
            profitLoss = entryInfo.getPrice().subtract(exitInfo.getPrice()).multiply(qtyBd);
        } else {
            profitLoss = exitInfo.getPrice().subtract(entryInfo.getPrice()).multiply(qtyBd);
        }

        // Subtract fees (proportional entry fees if partially exited)
        BigDecimal entryFees = entryInfo.getFees() != null ? entryInfo.getFees() : BigDecimal.ZERO;
        if (entryQty > 0 && realizedQty < entryQty) {
            entryFees = entryFees.multiply(qtyBd)
                    .divide(BigDecimal.valueOf(entryQty), DECIMAL_SCALE, ROUNDING_MODE);
        }
        BigDecimal exitFees = exitInfo.getFees() != null ? exitInfo.getFees() : BigDecimal.ZERO;
        profitLoss = profitLoss.subtract(entryFees.add(exitFees));

        BigDecimal initialInvestment = entryInfo.getPrice().multiply(qtyBd);
        if (entryInfo.getTotalValue() != null && entryInfo.getTotalValue().compareTo(BigDecimal.ZERO) > 0
                && (entryQty <= 0 || realizedQty == entryQty)) {
            initialInvestment = entryInfo.getTotalValue();
        }

        BigDecimal profitLossPercentage = initialInvestment.compareTo(BigDecimal.ZERO) > 0
                ? profitLoss.divide(initialInvestment, DECIMAL_SCALE, ROUNDING_MODE)
                        .multiply(BigDecimal.valueOf(100))
                : BigDecimal.ZERO;

        BigDecimal returnOnEquity = profitLossPercentage;

        long holdingTimeDays = 0;
        long holdingTimeHours = 0;
        long holdingTimeMinutes = 0;

        if (entryInfo.getTimestamp() != null && exitInfo.getTimestamp() != null) {
            Duration holdingTime = Duration.between(entryInfo.getTimestamp(), exitInfo.getTimestamp());
            if (!holdingTime.isNegative()) {
                holdingTimeDays = holdingTime.toDays();
                holdingTimeHours = holdingTime.toHours() % 24;
                holdingTimeMinutes = holdingTime.toMinutes() % 60;
            }
        }

        BigDecimal riskAmount = initialInvestment.multiply(new BigDecimal("0.02"))
                .setScale(DECIMAL_SCALE, ROUNDING_MODE);
        BigDecimal calculatedReward = riskAmount.multiply(new BigDecimal("2.0"));
        BigDecimal rewardAmount = profitLoss.compareTo(BigDecimal.ZERO) > 0
                ? profitLoss.max(calculatedReward)
                : calculatedReward;
        BigDecimal riskRewardRatio = riskAmount.compareTo(BigDecimal.ZERO) > 0
                ? rewardAmount.divide(riskAmount, DECIMAL_SCALE, ROUNDING_MODE)
                : BigDecimal.ONE;

        return TradeMetrics.builder()
                .profitLoss(profitLoss)
                .profitLossPercentage(profitLossPercentage)
                .returnOnEquity(returnOnEquity)
                .riskAmount(riskAmount)
                .rewardAmount(rewardAmount)
                .riskRewardRatio(riskRewardRatio)
                .holdingTimeDays(holdingTimeDays)
                .holdingTimeHours(holdingTimeHours)
                .holdingTimeMinutes(holdingTimeMinutes)
                .build();
    }
    
    /**
     * Determine the trade status based on entry/exit info and metrics
     */
    /**
     * Identifies separate trade cycles (buy-sell cycles) within the same symbol.
     * For example, if you buy 50, sell 50, then buy 10, sell 10, this should be treated as two separate trades.
     */
    List<List<TradeModel>> identifyTradeCycles(List<TradeModel> sortedTrades) {
        List<List<TradeModel>> tradeCycles = new ArrayList<>();
        if (sortedTrades == null || sortedTrades.isEmpty()) {
            return tradeCycles;
        }

        // Signed position is positive for long and negative for short. Each fill is
        // split at zero when it closes one side and opens the other.
        long currentPosition = 0;
        List<TradeModel> currentCycle = new ArrayList<>();
        for (TradeModel trade : sortedTrades) {
            if (trade == null || trade.getBasicInfo() == null || trade.getExecutionInfo() == null
                    || trade.getBasicInfo().getTradeType() == null
                    || trade.getExecutionInfo().getQuantity() == null
                    || trade.getExecutionInfo().getQuantity() <= 0) {
                continue;
            }
            TradeType tradeType = trade.getBasicInfo().getTradeType();
            long signedQuantity = trade.getExecutionInfo().getQuantity().longValue()
                    * (tradeType == TradeType.BUY ? 1L : -1L);

            if (currentPosition == 0 || Long.signum(currentPosition) == Long.signum(signedQuantity)) {
                currentCycle.add(trade);
                currentPosition += signedQuantity;
                continue;
            }

            long closeQuantity = Math.min(Math.abs(currentPosition), Math.abs(signedQuantity));
            currentCycle.add(withQuantity(trade, Math.toIntExact(closeQuantity)));
            currentPosition += Long.signum(signedQuantity) * closeQuantity;

            if (currentPosition == 0) {
                tradeCycles.add(new ArrayList<>(currentCycle));
                currentCycle.clear();
            }

            long openingQuantity = Math.abs(signedQuantity) - closeQuantity;
            if (openingQuantity > 0) {
                // The remainder of a reversal fill opens a new cycle on the opposite side.
                currentCycle.add(withQuantity(trade, Math.toIntExact(openingQuantity)));
                currentPosition = Long.signum(signedQuantity) * openingQuantity;
            }
        }

        if (!currentCycle.isEmpty()) {
            tradeCycles.add(new ArrayList<>(currentCycle));
        }
        return tradeCycles;
    }

    private static TradeModel withQuantity(TradeModel original, int quantity) {
        int originalQuantity = original.getExecutionInfo().getQuantity();
        BigDecimal fraction = BigDecimal.valueOf(quantity)
                .divide(BigDecimal.valueOf(originalQuantity), 12, RoundingMode.HALF_UP);
        TradeModel.Charges charges = original.getCharges();
        TradeModel.Financials financials = original.getFinancials();
        return TradeModel.builder()
                .basicInfo(original.getBasicInfo())
                .instrumentInfo(original.getInstrumentInfo())
                .fnoInfo(original.getFnoInfo())
                .executionInfo(ExecutionInfo.builder()
                        .tradeType(original.getExecutionInfo().getTradeType())
                        .auction(original.getExecutionInfo().getAuction())
                        .quantity(quantity)
                        .price(original.getExecutionInfo().getPrice())
                        .lotSize(original.getExecutionInfo().getLotSize())
                        .orderType(original.getExecutionInfo().getOrderType())
                        .build())
                .charges(charges == null ? null : TradeModel.Charges.builder()
                        .brokerage(scale(charges.getBrokerage(), fraction))
                        .stt(scale(charges.getStt(), fraction))
                        .transactionCharges(scale(charges.getTransactionCharges(), fraction))
                        .stampDuty(scale(charges.getStampDuty(), fraction))
                        .sebiCharges(scale(charges.getSebiCharges(), fraction))
                        .gst(scale(charges.getGst(), fraction))
                        .totalTaxes(scale(charges.getTotalTaxes(), fraction))
                        .build())
                .financials(financials == null ? null : TradeModel.Financials.builder()
                        .turnover(scale(financials.getTurnover(), fraction))
                        .netAmount(scale(financials.getNetAmount(), fraction))
                        .build())
                .build();
    }

    private static BigDecimal scale(BigDecimal value, BigDecimal fraction) {
        return value == null ? null : value.multiply(fraction);
    }

    private static String stableCycleId(String portfolioId, String symbol, TradePositionType positionType,
            List<TradeModel> cycle) {
        StringBuilder identity = new StringBuilder(String.valueOf(portfolioId)).append('|')
                .append(symbol == null ? "" : symbol.toUpperCase()).append('|').append(positionType);
        for (int index = 0; index < cycle.size(); index++) {
            TradeModel execution = cycle.get(index);
            var basic = execution.getBasicInfo();
            var details = execution.getExecutionInfo();
            identity.append('|').append(basic.getTradeId() == null || basic.getTradeId().isBlank()
                    ? String.valueOf(basic.getOrderExecutionTime()) + ':' + basic.getOrderId()
                    : basic.getTradeId())
                    .append('#').append(index).append(':').append(details.getTradeType()).append(':').append(details.getQuantity())
                    .append(':').append(details.getPrice());
        }
        return UUID.nameUUIDFromBytes(identity.toString().getBytes(StandardCharsets.UTF_8)).toString();
    }
    
    private TradeStatus determineTradeStatus(
        EntryExitInfo entryInfo,
        EntryExitInfo exitInfo,
        TradeMetrics metrics) {
        
        // If no exit or entry info, position is still open / incomplete
        if (entryInfo == null || exitInfo == null) {
            return TradeStatus.OPEN;
        }
        
        // Check if quantities match (position is fully closed)
        if (!Objects.equals(entryInfo.getQuantity(), exitInfo.getQuantity())) {
            return TradeStatus.OPEN; // Partially closed position
        }
        
        if (metrics == null || metrics.getProfitLoss() == null) {
            return TradeStatus.OPEN;
        }

        // Determine if it's a win, loss, or break-even
        if (metrics.getProfitLoss().compareTo(BigDecimal.ZERO) > 0) {
            return TradeStatus.WIN;
        } else if (metrics.getProfitLoss().compareTo(BigDecimal.ZERO) < 0) {
            return TradeStatus.LOSS;
        } else {
            return TradeStatus.BREAK_EVEN;
        }
    }

    /**
     * Cost basis when known; otherwise live mark × qty or import-mark × qty so
     * email demat books do not contribute ₹0 to portfolio card totalValue.
     */
    public static BigDecimal resolvePositionMarketOrCostValue(TradeDetails trade) {
        if (trade == null || trade.getEntryInfo() == null) {
            return BigDecimal.ZERO;
        }
        Integer qty = trade.getEntryInfo().getQuantity();
        BigDecimal cost = trade.getEntryInfo().getTotalValue();
        BigDecimal entryPx = trade.getEntryInfo().getPrice();
        boolean hasCost = (cost != null && cost.compareTo(BigDecimal.ZERO) > 0)
                || (entryPx != null && entryPx.compareTo(BigDecimal.ZERO) > 0);
        if (hasCost) {
            if (cost != null && cost.compareTo(BigDecimal.ZERO) > 0) {
                return cost;
            }
            if (entryPx != null && qty != null) {
                return entryPx.multiply(BigDecimal.valueOf(qty));
            }
        }
        if (qty == null || qty <= 0) {
            return BigDecimal.ZERO;
        }
        if (trade.getCurrentPrice() != null && trade.getCurrentPrice().compareTo(BigDecimal.ZERO) > 0) {
            return trade.getCurrentPrice().multiply(BigDecimal.valueOf(qty));
        }
        if (trade.getImportMarkPrice() != null && trade.getImportMarkPrice().compareTo(BigDecimal.ZERO) > 0) {
            return trade.getImportMarkPrice().multiply(BigDecimal.valueOf(qty));
        }
        return BigDecimal.ZERO;
    }
}
