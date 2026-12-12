package am.trade.api.service.impl;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import com.am.security.context.UserContext;
import am.trade.api.dto.FilterTradeDetailsRequest;
import am.trade.api.dto.FilterTradeDetailsResponse;
import am.trade.api.dto.FavoriteFilterResponse;
import am.trade.api.service.FavoriteFilterService;
import am.trade.exceptions.TradeFieldValidationException;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import am.trade.api.service.TradeApiService;
import am.trade.api.service.TradeManagementService;
import am.trade.api.validation.TradeValidator;
import am.trade.common.models.Attachment;
import am.trade.common.models.DerivativeInfo;
import am.trade.common.models.TradeDetails;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.services.cache.TradeReadSnapshotCache;
import am.trade.services.publisher.TradeHoldingEventPublisher;
import am.trade.services.service.PortfolioSyncInstrumentResolver;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.TradeProcessingService;
import am.trade.services.service.PortfolioPersistenceService;
import io.micrometer.observation.annotation.Observed;
import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Implementation of TradeApiService that handles trade API operations
 */
@Service
@RequiredArgsConstructor
@Observed(name = "trade.service", contextualName = "trade-api-service")
public class TradeApiServiceImpl implements TradeApiService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TradeApiServiceImpl.class);

    private final TradeManagementService tradeManagementService;
    private final TradeProcessingService tradeProcessingService;
    private final TradeDetailsService tradeDetailsService;
    private final PortfolioPersistenceService portfolioPersistenceService;
    private final TradeValidator tradeValidator;
    private final FavoriteFilterService favoriteFilterService;
    private final TradeHoldingEventPublisher tradeHoldingEventPublisher;
    private final PortfolioSyncInstrumentResolver portfolioSyncInstrumentResolver;
    private org.springframework.cache.CacheManager cacheManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCacheManager(org.springframework.cache.CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    @Override
    public List<TradeDetails> getTradeDetailsByPortfolioAndSymbols(String portfolioId, List<String> symbols) {
        log.info("Service: Fetching trade details for portfolio: {} with symbols: {}", portfolioId, symbols);
        List<TradeDetails> trades = tradeManagementService.getTradesBySymbols(portfolioId, symbols);

        // Verify ownership
        String currentUserId = UserContext.getUserIdOrThrow();
        return trades.stream()
                .filter(t -> currentUserId.equals(t.getUserId()))
                .filter(t -> {
                    boolean isValid = t.getTradeId() != null && t.getPortfolioId() != null &&
                            t.getStatus() != null && t.getTradePositionType() != null;
                    if (!isValid) {
                        log.warn(
                                "Filtering out corrupt trade record missing required fields. Trade ID: {}, Portfolio: {}",
                                t.getTradeId(), t.getPortfolioId());
                    }
                    return isValid;
                })
                .collect(Collectors.toList());
    }

    @Override
    public Page<TradeDetails> getTradeDetailsByPortfolioAndSymbolsPage(String portfolioId, List<String> symbols, Pageable pageable) {
        return getTradeDetailsByPortfolioAndSymbolsPage(portfolioId, symbols, pageable, true);
    }

    @Override
    public Page<TradeDetails> getTradeDetailsByPortfolioAndSymbolsPage(
            String portfolioId, List<String> symbols, Pageable pageable, boolean includeLivePrices) {
        log.info("Service: Fetching paginated trade details for portfolio: {} with symbols: {}", portfolioId, symbols);
        
        Page<TradeDetails> tradePage = includeLivePrices
                ? tradeManagementService.getTradesBySymbolsPage(portfolioId, symbols, pageable)
                : tradeManagementService.getTradesBySymbolsPageWithoutLivePrices(portfolioId, symbols, pageable);

        // Verify valid structure only (ownership is now verified by the DB query)
        List<TradeDetails> validTrades = tradePage.getContent().stream()
                .filter(t -> {
                    boolean isValid = t.getTradeId() != null && t.getPortfolioId() != null &&
                            t.getStatus() != null && t.getTradePositionType() != null;
                    if (!isValid) {
                        log.warn("Filtering out corrupt trade record missing required fields. Trade ID: {}, Portfolio: {}",
                                t.getTradeId(), t.getPortfolioId());
                    }
                    return isValid;
                })
                .collect(Collectors.toList());

        return new org.springframework.data.domain.PageImpl<>(validTrades, tradePage.getPageable(), tradePage.getTotalElements());
    }

    @Override
    @org.springframework.cache.annotation.CacheEvict(cacheNames = {"analyticsCache", "portfolioSummary", "tradeSummaryCache"}, allEntries = true)
    public TradeDetails addTrade(TradeDetails tradeDetails) {
        if (tradeDetails == null) {
            log.error("Cannot add null trade");
            return null;
        }

        // Securely inject the authenticated user's ID
        tradeDetails.setUserId(UserContext.getUserIdOrThrow());
        
        if (tradeDetails.getSymbol() != null) {
            tradeDetails.setSymbol(tradeDetails.getSymbol().trim().toUpperCase());
        }

        // Default position type before validation so required checks pass
        if (tradeDetails.getTradePositionType() == null) {
            log.info("Trade position type not specified for symbol {}, defaulting to LONG", tradeDetails.getSymbol());
            tradeDetails.setTradePositionType(TradePositionType.LONG);
        }

        log.info("Service: Adding new trade for portfolio: {} and symbol: {} by user: {}",
                tradeDetails.getPortfolioId(), tradeDetails.getSymbol(), tradeDetails.getUserId());

        // Authoritative write-path validation (throws → 400)
        tradeValidator.validateTrade(tradeDetails);

        // Never trust client-forged P&L — compute server-side for closed trades; null for open
        tradeDetails.setMetrics(recomputeServerMetricsIfClosed(tradeDetails));

        // Generate a new trade ID if not provided
        if (tradeDetails.getTradeId() == null || tradeDetails.getTradeId().isEmpty()) {
            tradeDetails.setTradeId(UUID.randomUUID().toString());
        }

        // Save trade details and process for portfolio aggregation
        TradeDetails savedTrade = tradeDetailsService.saveTradeDetails(tradeDetails);
        TradeReadSnapshotCache.invalidateUser(cacheManager, tradeDetails.getUserId());
        if (savedTrade != null) {
            tradeProcessingService.applyTradesDelta(
                    List.of(savedTrade),
                    savedTrade.getPortfolioId(),
                    savedTrade.getUserId());

            // Notify Portfolio service via am-portfolio topic.
            // For an open trade this emits a single BUY event.
            // For a closed trade (WIN/LOSS/BREAK_EVEN) that is saved with exitInfo already
            // populated, we emit BUY first (the entry) then SELL (the exit). The helper
            // method reads exitInfo automatically, so we only need to determine the action.
            try {
                boolean isClosed = savedTrade.getExitInfo() != null
                        && savedTrade.getExitInfo().getQuantity() != null;

                publishPortfolioSyncEvent(savedTrade, "BUY");

                if (isClosed) {
                    // Also fire SELL so am-portfolio can record the exit
                    publishPortfolioSyncEvent(savedTrade, "SELL");
                }
            } catch (Exception e) {
                log.error("Failed to publish portfolio sync event for symbol: {}. Trade was saved successfully.",
                        savedTrade.getSymbol(), e);
            }
        }

        return savedTrade;
    }

    /**
     * Publishes a holding update event to the am-portfolio Kafka topic.
     *
     * <p>For an OPEN trade, only the entry (BUY) details are populated.
     * For a closed trade (WIN / LOSS / BREAK_EVEN), both the entry details
     * AND the exit (sell) details plus realised P&L are included so the
     * am-portfolio consumer can correctly update holdings and record P&L.</p>
     *
     * @param savedTrade the fully-saved trade record
     * @param action     "BUY", "SELL", or "UPDATE"
     */
    private void publishPortfolioSyncEvent(TradeDetails savedTrade, String action) {
        // Resolve + persist only for live trades. DELETE must not re-save after deleteByTradeId.
        if (!"DELETE".equalsIgnoreCase(action)) {
            portfolioSyncInstrumentResolver.resolveForSync(savedTrade);
            try {
                tradeDetailsService.saveTradeDetails(savedTrade);
            } catch (Exception ex) {
                log.warn("Failed to persist resolved symbol before portfolio sync (tradeId={}): {}",
                        savedTrade.getTradeId(), ex.getMessage());
            }
        }

        // ── Instrument metadata ──────────────────────────────────────────────
        String assetType = savedTrade.getInstrumentInfo() != null
                && savedTrade.getInstrumentInfo().getSegment() != null
                        ? savedTrade.getInstrumentInfo().getSegment().name()
                        : "EQUITY";

        String isin = savedTrade.getInstrumentInfo() != null
                ? savedTrade.getInstrumentInfo().getIsin()
                : null;
        String name = savedTrade.getInstrumentInfo() != null
                ? savedTrade.getInstrumentInfo().getDescription()
                : null;

        // ── Trade status ─────────────────────────────────────────────────────
        // A trade is only truly "closed" if it has exitInfo with a quantity.
        // If exitInfo is absent the position is open — regardless of whatever
        // the status field says.  This guard prevents data inconsistencies
        // (e.g. a trade saved with status=WIN but no exitInfo) from leaking
        // into the Kafka message and breaking portfolio calculations.
        boolean hasExitInfo = savedTrade.getExitInfo() != null
                && savedTrade.getExitInfo().getQuantity() != null;

        String tradeStatus;
        if (!hasExitInfo) {
            // No exit recorded → position is still open
            tradeStatus = "OPEN";
        } else if (savedTrade.getStatus() != null) {
            tradeStatus = savedTrade.getStatus().name();
        } else {
            // exitInfo exists but status was not set — log a warning
            log.warn("Trade {} has exitInfo but no status set. Defaulting tradeStatus to OPEN in Kafka event.",
                    savedTrade.getTradeId());
            tradeStatus = "OPEN";
        }

        // ── Entry (BUY) details ──────────────────────────────────────────────
        BigDecimal entryQuantity = savedTrade.getEntryInfo() != null
                && savedTrade.getEntryInfo().getQuantity() != null
                        ? BigDecimal.valueOf(savedTrade.getEntryInfo().getQuantity())
                        : BigDecimal.ZERO;

        BigDecimal entryPrice = savedTrade.getEntryInfo() != null
                && savedTrade.getEntryInfo().getPrice() != null
                        ? savedTrade.getEntryInfo().getPrice()
                        : BigDecimal.ZERO;

        BigDecimal investmentValue = entryPrice.multiply(entryQuantity);

        // ── Exit (SELL) details — only for closed trades ─────────────────────
        BigDecimal sellQuantity = null;
        BigDecimal sellPrice = null;
        BigDecimal saleValue = null;
        BigDecimal profitLoss = null;

        if (savedTrade.getExitInfo() != null && savedTrade.getExitInfo().getQuantity() != null) {
            sellQuantity = BigDecimal.valueOf(savedTrade.getExitInfo().getQuantity());
            sellPrice = savedTrade.getExitInfo().getPrice() != null
                    ? savedTrade.getExitInfo().getPrice()
                    : BigDecimal.ZERO;
            saleValue = sellPrice.multiply(sellQuantity);

            // Proportional investment cost for the sold quantity
            // (handles partial sells where sellQuantity < entryQuantity)
            BigDecimal proportionalCost = entryQuantity.compareTo(BigDecimal.ZERO) != 0
                    ? investmentValue.multiply(sellQuantity).divide(entryQuantity, 2, java.math.RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;
            profitLoss = saleValue.subtract(proportionalCost);
        }

        // ── Build the equity position payload ────────────────────────────────
        am.trade.models.kafka.EquityPosition equity = am.trade.models.kafka.EquityPosition.builder()
                .symbol(savedTrade.getSymbol())
                .assetType(assetType)
                .quantity(entryQuantity)
                .avgBuyingPrice(entryPrice)
                .investmentValue(investmentValue)
                .sellQuantity(sellQuantity)
                .sellPrice(sellPrice)
                .saleValue(saleValue)
                .profitLoss(profitLoss)
                .tradeStatus(tradeStatus)
                .action(action)
                .isin(isin)
                .name(name)
                .build();

        // ── Resolve broker type from first trade execution ───────────────────
        String brokerType = "OTHER";
        if (savedTrade.getTradeExecutions() != null && !savedTrade.getTradeExecutions().isEmpty()) {
            am.trade.common.models.TradeModel execution = savedTrade.getTradeExecutions().get(0);
            if (execution != null && execution.getBasicInfo() != null
                    && execution.getBasicInfo().getBrokerType() != null) {
                brokerType = execution.getBasicInfo().getBrokerType().name();
            }
        }
        
        // Fallback: resolve from the portfolio metadata if it's still OTHER
        if ("OTHER".equals(brokerType)) {
            Optional<am.trade.common.models.PortfolioModel> portfolioOpt = portfolioPersistenceService.findByPortfolioId(savedTrade.getPortfolioId());
            if (portfolioOpt.isPresent() && portfolioOpt.get().getName() != null) {
                // If the name is something like "Zerodha", we can extract it.
                // Or better, since trade doesn't have a brokerType field on PortfolioModel,
                // we can just extract it from the name if it matches a known broker.
                String pfName = portfolioOpt.get().getName().toUpperCase();
                for (am.trade.models.enums.BrokerType bt : am.trade.models.enums.BrokerType.values()) {
                    if (pfName.contains(bt.name()) || pfName.contains(bt.getCode().toUpperCase())) {
                        brokerType = bt.name();
                        break;
                    }
                }
            }
        }
        String portfolioName = savedTrade.getPortfolioId();
        am.trade.common.models.PortfolioModel portfolio = portfolioPersistenceService.findByPortfolioId(savedTrade.getPortfolioId()).orElse(null);
        if (portfolio != null && portfolio.getName() != null) {
            portfolioName = portfolio.getName();
        }

        // ── Build and publish the event ──────────────────────────────────────
        am.trade.models.kafka.PortfolioSyncEvent syncEvent = am.trade.models.kafka.PortfolioSyncEvent.builder()
                .id(savedTrade.getPortfolioId())
                .portfolioId(portfolioName)
                .action(action)
                .brokerType(brokerType)
                .userId(savedTrade.getUserId())
                .portfolioKind(portfolio != null && portfolio.getKind() != null ? portfolio.getKind() : "BROKER")
                .equities(List.of(equity))
                .timestamp(LocalDateTime.now())
                .build();

        log.info("Publishing portfolio sync event for symbol: {}, action: {}, tradeStatus: {}, portfolioId: {}",
                savedTrade.getSymbol(), action, tradeStatus, savedTrade.getPortfolioId());
        try {
            tradeHoldingEventPublisher.publishHoldingUpdate(syncEvent);
        } catch (Exception e) {
            log.error("Failed to publish portfolio sync event for trade: {}. Error: {}", savedTrade.getTradeId(), e.getMessage());
        }
    }

    @Override
    @org.springframework.cache.annotation.CacheEvict(cacheNames = {"analyticsCache", "portfolioSummary", "tradeSummaryCache"}, allEntries = true)
    public TradeDetails updateTrade(String tradeId, TradeDetails tradeDetails) {
        if (tradeId == null || tradeId.isEmpty() || tradeDetails == null) {
            log.error("Cannot update trade: invalid trade ID or trade details");
            throw new IllegalArgumentException("Invalid trade ID or trade details");
        }

        log.info("Service: Updating trade with ID: {}", tradeId);

        // Validate that the trade exists
        Optional<TradeDetails> existingTradeOpt = tradeDetailsService.findModelByTradeId(tradeId);
        if (existingTradeOpt.isEmpty()) {
            log.error("Trade with ID {} not found", tradeId);
            throw new IllegalArgumentException("Trade not found with ID: " + tradeId);
        }

        // Get the original trade
        TradeDetails originalTrade = existingTradeOpt.get();

        // Verify ownership
        String currentUserId = UserContext.getUserIdOrThrow();
        if (!currentUserId.equals(originalTrade.getUserId())) {
            log.warn("Security Alert: User {} attempted to update trade {} owned by user {}",
                    currentUserId, tradeId, originalTrade.getUserId());
            throw new SecurityException("You do not have permission to modify this trade");
        }

        // Validate non-editable fields
        validateNonEditableFields(originalTrade, tradeDetails);

        // Ensure the trade ID in the path matches the one in the body
        tradeDetails.setTradeId(tradeId);

        // Preserve non-editable fields from the original trade
        preserveNonEditableFields(originalTrade, tradeDetails);

        if (tradeDetails.getSymbol() != null) {
            tradeDetails.setSymbol(tradeDetails.getSymbol().trim().toUpperCase());
        }
        if (tradeDetails.getTradePositionType() == null) {
            tradeDetails.setTradePositionType(
                    originalTrade.getTradePositionType() != null
                            ? originalTrade.getTradePositionType()
                            : TradePositionType.LONG);
        }
        if (tradeDetails.getStatus() == null) {
            tradeDetails.setStatus(originalTrade.getStatus());
        }

        // Same hard rules as create
        tradeValidator.validateTrade(tradeDetails);

        // Never trust client-forged P&L — compute server-side for closed trades; null for open
        tradeDetails.setMetrics(recomputeServerMetricsIfClosed(tradeDetails));

        // Handle attachments merging
        handleAttachmentsMerging(tradeId, tradeDetails, originalTrade);

        // Save and process trade
        TradeDetails savedTrade = tradeDetailsService.saveTradeDetails(tradeDetails);
        TradeReadSnapshotCache.invalidateUser(cacheManager, currentUserId);
        if (savedTrade != null) {
            tradeProcessingService.applyTradeUpdateDelta(originalTrade, savedTrade, savedTrade.getPortfolioId(), savedTrade.getUserId());

            // Determine the correct action and emit the Kafka event.
            // The helper reads all fields (entryInfo, exitInfo, status) from savedTrade itself.
            boolean isNewSell = savedTrade.getExitInfo() != null
                    && savedTrade.getExitInfo().getQuantity() != null
                    && originalTrade.getExitInfo() == null;

            boolean isExitQuantityChanged = savedTrade.getExitInfo() != null
                    && savedTrade.getExitInfo().getQuantity() != null
                    && originalTrade.getExitInfo() != null
                    && !originalTrade.getExitInfo().getQuantity().equals(savedTrade.getExitInfo().getQuantity());

            if (isNewSell || isExitQuantityChanged) {
                // A sell event just happened or the sold quantity changed
                publishPortfolioSyncEvent(savedTrade, "SELL");
            } else {
                // Metadata edit only — no position change
                publishPortfolioSyncEvent(savedTrade, "UPDATE");
            }
        }

        return savedTrade;
    }
    
    @Override
    @org.springframework.cache.annotation.CacheEvict(cacheNames = {"analyticsCache", "portfolioSummary", "tradeSummaryCache"}, allEntries = true)
    public void deleteTrade(String tradeId) {
        log.info("Deleting trade with ID: {}", tradeId);

        // Find existing trade to verify ownership
        TradeDetails existingTrade = tradeDetailsService.findModelByTradeId(tradeId)
                .orElseThrow(() -> new IllegalArgumentException("Trade not found with ID: " + tradeId));

        // Get current user ID
        String userId = UserContext.getUserIdOrThrow();

        // Verify ownership
        if (!existingTrade.getUserId().equals(userId)) {
            log.error("User {} attempted to delete trade {} owned by {}", 
                    userId, tradeId, existingTrade.getUserId());
            throw new IllegalArgumentException("You are not authorized to delete this trade");
        }

        // Delete the trade
        tradeDetailsService.deleteByTradeId(tradeId);
        TradeReadSnapshotCache.invalidateUser(cacheManager, userId);

        // Recalculate portfolio metrics
        List<TradeDetails> remainingTrades = tradeDetailsService.findModelsByPortfolioId(existingTrade.getPortfolioId());
        tradeProcessingService.processTradeDetailsWithObjects(remainingTrades, existingTrade.getPortfolioId(), userId);

        // Publish event to am-portfolio service
        publishPortfolioSyncEvent(existingTrade, "DELETE");
    }

    /**
     * Validates that non-editable fields haven't been changed in the update request
     * 
     * @param originalTrade The original trade details
     * @param updatedTrade  The updated trade details
     * @throws TradeFieldValidationException with HTTP 400 Bad Request if
     *                                       non-editable fields are modified
     */
    private void validateNonEditableFields(TradeDetails originalTrade, TradeDetails updatedTrade) {
        // Create a validation exception builder to collect all validation errors
        TradeFieldValidationException.TradeFieldValidationExceptionBuilder exceptionBuilder = TradeFieldValidationException
                .fieldBuilder("Trade update contains modifications to non-editable fields");

        boolean hasErrors = false;

        // Check portfolio ID - non-editable
        if (updatedTrade.getPortfolioId() != null && !updatedTrade.getPortfolioId().isEmpty()
                && !updatedTrade.getPortfolioId().equals(originalTrade.getPortfolioId())) {
            exceptionBuilder.addFieldError("portfolioId", "Portfolio ID cannot be modified");
            hasErrors = true;
        }

        // Check user ID - non-editable
        if (updatedTrade.getUserId() != null && !updatedTrade.getUserId().equals(originalTrade.getUserId())) {
            exceptionBuilder.addFieldError("userId", "User ID cannot be modified");
            hasErrors = true;
        }

        // If any non-editable fields were modified, throw the validation exception with
        // all errors
        if (hasErrors) {
            TradeFieldValidationException exception = exceptionBuilder.build();
            log.warn("Attempt to modify non-editable fields for trade {}. Errors: {}", 
                     originalTrade.getTradeId(), exception.getErrors());
            throw exception;
        }
    }

    /**
     * Preserves non-editable fields from the original trade in the updated trade
     * 
     * @param originalTrade The original trade details
     * @param updatedTrade  The updated trade details
     */
    private void preserveNonEditableFields(TradeDetails originalTrade, TradeDetails updatedTrade) {
        // Preserve user ID
        updatedTrade.setUserId(originalTrade.getUserId());

        // Preserve portfolio ID
        updatedTrade.setPortfolioId(originalTrade.getPortfolioId());

        // Entry info core details (price, size) are now editable.
        // We only preserve entry info if it was completely stripped out by mistake
        if (originalTrade.getEntryInfo() != null && updatedTrade.getEntryInfo() == null) {
            updatedTrade.setEntryInfo(originalTrade.getEntryInfo());
        }

        // Use updated trade executions completely, just ensure tradeId is set properly
        if (updatedTrade.getTradeExecutions() != null) {
            for (am.trade.common.models.TradeModel execution : updatedTrade.getTradeExecutions()) {
                if (execution.getBasicInfo() != null) {
                    execution.getBasicInfo().setTradeId(originalTrade.getTradeId());
                }
            }
        } else {
            updatedTrade.setTradeExecutions(originalTrade.getTradeExecutions());
        }
    }

    /**
     * Handle merging of attachments between original and updated trade
     * 
     * @param tradeId       The ID of the trade being updated
     * @param updatedTrade  The updated trade details
     * @param originalTrade The original trade details
     */
    private void handleAttachmentsMerging(String tradeId, TradeDetails updatedTrade, TradeDetails originalTrade) {
        // Handle trade analysis images if present in update
        if (updatedTrade.getAttachments() != null && !updatedTrade.getAttachments().isEmpty()) {
            log.info("New trade analysis images provided for trade update: {} images",
                    updatedTrade.getAttachments().size());

            // If original trade had images, merge them with new ones
            if (originalTrade.getAttachments() != null && !originalTrade.getAttachments().isEmpty()) {
                // Create a new list with both existing and new attachments
                List<Attachment> mergedAttachments = new ArrayList<>(originalTrade.getAttachments());
                mergedAttachments.addAll(updatedTrade.getAttachments());
                updatedTrade.setAttachments(mergedAttachments);
                log.info("Merged {} existing and {} new attachments for trade {}",
                        originalTrade.getAttachments().size(), updatedTrade.getAttachments().size(), tradeId);
            }
            // Otherwise keep the new attachments as is
        } else if (originalTrade.getAttachments() != null && !originalTrade.getAttachments().isEmpty()) {
            // Preserve existing images if not provided in update
            updatedTrade.setAttachments(new ArrayList<>(originalTrade.getAttachments()));
            log.info("Preserving existing {} attachments for trade {}",
                    originalTrade.getAttachments().size(), tradeId);
        }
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
                "Service: Filtering trades with criteria - portfolioIds: {}, symbols: {}, statuses: {}, startDate: {}, endDate: {}, strategies: {}",
                portfolioIds, symbols, statuses, startDate, endDate, strategies);

        Page<TradeDetails> tradesPage = tradeManagementService.getTradesByFilters(
                portfolioIds, symbols, statuses, startDate, endDate, strategies, pageable);

        // Verify ownership
        String currentUserId = UserContext.getUserIdOrThrow();
        List<TradeDetails> filteredList = tradesPage.getContent().stream()
                .filter(t -> currentUserId.equals(t.getUserId()))
                .collect(Collectors.toList());

        return new org.springframework.data.domain.PageImpl<>(filteredList, pageable, filteredList.size());
    }

    @Override
    @org.springframework.cache.annotation.CacheEvict(cacheNames = {"analyticsCache", "portfolioSummary", "tradeSummaryCache"}, allEntries = true)
    public List<TradeDetails> addOrUpdateTrades(List<TradeDetails> tradeDetailsList) {
        if (tradeDetailsList == null || tradeDetailsList.isEmpty()) {
            log.warn("Empty or null trade details list provided");
            return Collections.emptyList();
        }

        log.info("Service: Processing batch of {} trades", tradeDetailsList.size());

        try {
            // Validate all trades in batch
            validateTradesBatch(tradeDetailsList);

            // Generate trade IDs for new trades and prepare trades for saving
            prepareTradesForSaving(tradeDetailsList);

            // Log batch statistics
            logBatchStatistics(tradeDetailsList);

            // Save all trades in a single operation
            List<TradeDetails> savedTrades = tradeDetailsService.saveAllTradeDetails(tradeDetailsList);

            // Process the saved trades to update portfolio metrics
            if (!savedTrades.isEmpty()) {
                TradeDetails representativeTrade = savedTrades.get(0);
                tradeProcessingService.processTradeDetailsWithObjects(
                        savedTrades,
                        representativeTrade.getPortfolioId(),
                        representativeTrade.getUserId());
                TradeReadSnapshotCache.invalidateUser(cacheManager, representativeTrade.getUserId());
            }

            return savedTrades;
        } catch (Exception e) {
            log.error("Error processing batch of trades: {}", e.getMessage(), e);
            throw e;
        }
    }

    /**
     * Validates all trades in a batch
     * 
     * @param trades List of trades to validate
     */
    private void validateTradesBatch(List<TradeDetails> trades) {
        String userId = UserContext.getUserIdOrThrow();
        for (TradeDetails trade : trades) {
            trade.setUserId(userId);
            if (trade.getSymbol() != null) {
                trade.setSymbol(trade.getSymbol().trim().toUpperCase());
            }
            if (trade.getTradePositionType() == null) {
                trade.setTradePositionType(TradePositionType.LONG);
            }
            tradeValidator.validateTrade(trade);
            // Never trust client-forged P&L in batch either — compute server-side for closed trades
            trade.setMetrics(recomputeServerMetricsIfClosed(trade));
        }
        log.info("All trades in batch passed validation");
    }

    /**
     * Prepares trades for saving by generating IDs for new trades
     * 
     * @param trades List of trades to prepare
     */
    private void prepareTradesForSaving(List<TradeDetails> trades) {
        trades.forEach(trade -> {
            if (trade.getTradeId() == null || trade.getTradeId().isEmpty()) {
                trade.setTradeId(UUID.randomUUID().toString());
            }
        });
    }

    /**
     * Logs statistics about the batch of trades
     * 
     * @param trades List of trades to analyze
     */
    private void logBatchStatistics(List<TradeDetails> trades) {
        // Log information about trade analysis images in the batch
        long tradesWithImages = trades.stream()
                .filter(trade -> trade.getAttachments() != null && !trade.getAttachments().isEmpty())
                .count();

        if (tradesWithImages > 0) {
            log.info("{} out of {} trades in batch contain attachments", tradesWithImages, trades.size());
        }

        // Log information about psychology data
        long tradesWithPsychology = trades.stream()
                .filter(trade -> trade.getPsychologyData() != null)
                .count();

        if (tradesWithPsychology > 0) {
            log.info("{} out of {} trades in batch contain psychology data", tradesWithPsychology, trades.size());
        }
    }

    @Override
    public List<TradeDetails> getTradeDetailsByTradeIds(List<String> tradeIds) {
        if (tradeIds == null || tradeIds.isEmpty()) {
            log.warn("Empty trade IDs list provided");
            return Collections.emptyList();
        }

        log.info("Service: Fetching trade details for {} trade IDs in a single database call", tradeIds.size());

        try {
            // Use the efficient method that makes a single database call
            List<TradeDetails> allTradeDetails = tradeDetailsService.findModelsByTradeIds(tradeIds);

            // Verify ownership
            String currentUserId = UserContext.getUserIdOrThrow();
            List<TradeDetails> tradeDetails = allTradeDetails.stream()
                    .filter(t -> currentUserId.equals(t.getUserId()))
                    .collect(Collectors.toList());

            // Log success metrics
            int foundCount = tradeDetails.size();
            int requestedCount = tradeIds.size();

            if (foundCount < requestedCount) {
                log.warn("Only found {} trades out of {} requested IDs for user {}", foundCount, requestedCount,
                        currentUserId);
            } else {
                log.info("Successfully retrieved all {} requested trade details", requestedCount);
            }

            return tradeDetails;
        } catch (Exception e) {
            log.error("Error retrieving trade details for {} IDs: {}", tradeIds.size(), e.getMessage(), e);
            throw e;
        }
    }

    @Override
    public FilterTradeDetailsResponse filterTradeDetails(FilterTradeDetailsRequest request,
            org.springframework.data.domain.Pageable pageable) {
        String userId = UserContext.getUserIdOrThrow();
        log.info("Filtering trade details for user: {} with filter ID: {}",
                userId, request.getFavoriteFilterId());

        // If favorite filter ID is provided, merge with saved filter
        FilterTradeDetailsRequest effectiveFilter = request;
        String appliedFilterName = null;

        if (request.getFavoriteFilterId() != null && !request.getFavoriteFilterId().isEmpty()) {
            effectiveFilter = mergeFavoriteFilter(request, userId);
            appliedFilterName = getFilterName(userId, request.getFavoriteFilterId());
        }

        am.trade.common.models.MetricsFilterConfig config = effectiveFilter.getMetricsConfig();
        if (config == null || config.getPortfolioIds() == null || config.getPortfolioIds().isEmpty()) {
            log.warn("No metrics configuration or portfolio IDs provided in filter request");
            return buildFilterResponse(Collections.emptyList(), 0, effectiveFilter, appliedFilterName, null);
        }

        // Extract DB-compatible filter parameters from the config
        List<String> symbols = config.getInstruments();
        List<TradeStatus> statuses = extractStatusFilter(config);
        List<String> strategies = extractStrategyFilter(config);
        LocalDate startDate = extractStartDateFilter(config);
        LocalDate endDate = extractEndDateFilter(config);

        // Use a large unpaged query only when no Pageable is provided,
        // otherwise pass the caller's Pageable directly to the DB.
        org.springframework.data.domain.Pageable effectivePageable =
                (pageable != null && pageable.isPaged()) ? pageable : org.springframework.data.domain.Pageable.unpaged();

        // Route to the DB-side filtered + paginated query.
        // This avoids loading ALL trades for a portfolio into the JVM before filtering.
        org.springframework.data.domain.Page<TradeDetails> dbPage =
                tradeManagementService.getTradesByFilters(
                        config.getPortfolioIds(), symbols, statuses, startDate, endDate, strategies, effectivePageable);

        // Apply the remaining advanced in-memory-only filters (positionType, holdingTime,
        // tags, P&L range, options/instrument filters) only on the page content, which
        // is bounded by the page size (typically 10-50 items).
        String currentUserId = userId;
        List<TradeDetails> filteredContent = dbPage.getContent().stream()
                .filter(trade -> currentUserId.equals(trade.getUserId()))
                .filter(trade -> matchesAdvancedFilters(trade, config))
                .collect(Collectors.toList());

        if (pageable != null && pageable.isPaged()) {
            int pageSize = pageable.getPageSize();
            int totalPages = pageSize > 0
                    ? (int) Math.ceil((double) dbPage.getTotalElements() / pageSize)
                    : 1;
            PaginationResult paginationResult = new PaginationResult(
                    filteredContent,
                    pageable.getPageNumber(),
                    pageSize,
                    totalPages,
                    pageable.getPageNumber() == 0,
                    !dbPage.hasNext());
            return buildFilterResponse(filteredContent, dbPage.getTotalElements(),
                    effectiveFilter, appliedFilterName, paginationResult);
        }

        return buildFilterResponse(filteredContent, filteredContent.size(),
                effectiveFilter, appliedFilterName, null);
    }

    private FilterTradeDetailsRequest mergeFavoriteFilter(FilterTradeDetailsRequest request, String userId) {
        try {
            // Get saved filter configuration
            FavoriteFilterResponse savedFilter = favoriteFilterService.getFilterById(
                    userId,
                    request.getFavoriteFilterId());

            // If request has no metrics config, use saved filter's config
            if (request.getMetricsConfig() == null) {
                return FilterTradeDetailsRequest.builder()
                        .metricsConfig(savedFilter.getFilterConfig())
                        .favoriteFilterId(request.getFavoriteFilterId())
                        .build();
            }

            // Otherwise, merge configurations (request overrides saved filter)
            am.trade.common.models.MetricsFilterConfig mergedConfig = am.trade.common.models.MetricsFilterConfig
                    .builder()
                    .portfolioIds(mergeList(request.getMetricsConfig().getPortfolioIds(),
                            savedFilter.getFilterConfig().getPortfolioIds()))
                    .instruments(mergeList(request.getMetricsConfig().getInstruments(),
                            savedFilter.getFilterConfig().getInstruments()))
                    .dateRange(request.getMetricsConfig().getDateRange() != null
                            ? request.getMetricsConfig().getDateRange()
                            : savedFilter.getFilterConfig().getDateRange())
                    .timePeriod(request.getMetricsConfig().getTimePeriod() != null
                            ? request.getMetricsConfig().getTimePeriod()
                            : savedFilter.getFilterConfig().getTimePeriod())
                    .tradeCharacteristics(request.getMetricsConfig().getTradeCharacteristics() != null
                            ? request.getMetricsConfig().getTradeCharacteristics()
                            : savedFilter.getFilterConfig().getTradeCharacteristics())
                    .profitLossFilters(request.getMetricsConfig().getProfitLossFilters() != null
                            ? request.getMetricsConfig().getProfitLossFilters()
                            : savedFilter.getFilterConfig().getProfitLossFilters())
                    .instrumentFilters(request.getMetricsConfig().getInstrumentFilters() != null
                            ? request.getMetricsConfig().getInstrumentFilters()
                            : savedFilter.getFilterConfig().getInstrumentFilters())
                    .metricTypes(request.getMetricsConfig().getMetricTypes() != null
                            ? request.getMetricsConfig().getMetricTypes()
                            : savedFilter.getFilterConfig().getMetricTypes())
                    .groupBy(request.getMetricsConfig().getGroupBy() != null ? request.getMetricsConfig().getGroupBy()
                            : savedFilter.getFilterConfig().getGroupBy())
                    .build();

            return FilterTradeDetailsRequest.builder()
                    .metricsConfig(mergedConfig)
                    .favoriteFilterId(request.getFavoriteFilterId())
                    .build();
        } catch (Exception e) {
            log.warn("Could not merge with favorite filter: {}", e.getMessage());
            return request;
        }
    }

    private List<String> mergeList(List<String> requested, List<String> saved) {
        return requested != null && !requested.isEmpty() ? requested : saved;
    }

    private String getFilterName(String userId, String filterId) {
        try {
            FavoriteFilterResponse filter = favoriteFilterService.getFilterById(userId, filterId);
            return filter.getName();
        } catch (Exception e) {
            log.warn("Could not get filter name: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Extracts the statuses filter from the config's tradeCharacteristics map and
     * converts the String list to a typed {@link TradeStatus} list for DB queries.
     */
    @SuppressWarnings("unchecked")
    private List<TradeStatus> extractStatusFilter(am.trade.common.models.MetricsFilterConfig config) {
        if (config.getTradeCharacteristics() == null
                || config.getTradeCharacteristics().get("statuses") == null) {
            return null;
        }
        List<String> statusStrings = (List<String>) config.getTradeCharacteristics().get("statuses");
        return statusStrings.stream()
                .map(s -> {
                    try { return TradeStatus.valueOf(s); } catch (IllegalArgumentException e) { return null; }
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    /**
     * Extracts the strategies filter from the config's tradeCharacteristics map.
     */
    @SuppressWarnings("unchecked")
    private List<String> extractStrategyFilter(am.trade.common.models.MetricsFilterConfig config) {
        if (config.getTradeCharacteristics() == null
                || config.getTradeCharacteristics().get("strategies") == null) {
            return null;
        }
        return (List<String>) config.getTradeCharacteristics().get("strategies");
    }

    private LocalDate extractStartDateFilter(am.trade.common.models.MetricsFilterConfig config) {
        if (config.getDateRange() == null || config.getDateRange().get("startDate") == null) {
            return null;
        }
        try {
            return LocalDate.parse(config.getDateRange().get("startDate").toString());
        } catch (Exception e) {
            log.warn("Could not parse startDate from filter config: {}", e.getMessage());
            return null;
        }
    }

    private LocalDate extractEndDateFilter(am.trade.common.models.MetricsFilterConfig config) {
        if (config.getDateRange() == null || config.getDateRange().get("endDate") == null) {
            return null;
        }
        try {
            return LocalDate.parse(config.getDateRange().get("endDate").toString());
        } catch (Exception e) {
            log.warn("Could not parse endDate from filter config: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Applies the advanced in-memory-only filters: positionType, tags, holdingTime,
     * profitLoss range, and instrument/options filters.
     *
     * The DB-compatible filters (symbol, dateRange, status, strategy) are already
     * handled upstream by the MongoDB query in getTradesByFilters, so they are NOT
     * repeated here to avoid double-filtering.
     */
    @SuppressWarnings("unchecked")
    private boolean matchesAdvancedFilters(TradeDetails trade, am.trade.common.models.MetricsFilterConfig config) {
        if (config.getTradeCharacteristics() != null) {
            // Position type filter
            if (config.getTradeCharacteristics().get("positionTypes") != null) {
                List<String> positionTypes = (List<String>) config.getTradeCharacteristics().get("positionTypes");
                if (trade.getTradePositionType() == null
                        || !positionTypes.contains(trade.getTradePositionType().name())) {
                    return false;
                }
            }
            // Tags filter
            if (config.getTradeCharacteristics().get("tags") != null) {
                List<String> tags = (List<String>) config.getTradeCharacteristics().get("tags");
                if (trade.getTags() == null || trade.getTags().isEmpty()) {
                    return false;
                }
                if (tags.stream().noneMatch(tag -> trade.getTags().contains(tag))) {
                    return false;
                }
            }
            // Holding time filters
            if (config.getTradeCharacteristics().get("minHoldingTimeHours") != null
                    && trade.getMetrics() != null) {
                Integer minHours = (Integer) config.getTradeCharacteristics().get("minHoldingTimeHours");
                if (trade.getMetrics().getHoldingTimeHours() < minHours) {
                    return false;
                }
            }
            if (config.getTradeCharacteristics().get("maxHoldingTimeHours") != null
                    && trade.getMetrics() != null) {
                Integer maxHours = (Integer) config.getTradeCharacteristics().get("maxHoldingTimeHours");
                if (trade.getMetrics().getHoldingTimeHours() > maxHours) {
                    return false;
                }
            }
        }
        // Profit/Loss filters
        if (config.getProfitLossFilters() != null && trade.getMetrics() != null) {
            if (config.getProfitLossFilters().get("minProfitLoss") != null) {
                Double minPL = ((Number) config.getProfitLossFilters().get("minProfitLoss")).doubleValue();
                if (trade.getMetrics().getProfitLoss() == null
                        || trade.getMetrics().getProfitLoss().doubleValue() < minPL) {
                    return false;
                }
            }
            if (config.getProfitLossFilters().get("maxProfitLoss") != null) {
                Double maxPL = ((Number) config.getProfitLossFilters().get("maxProfitLoss")).doubleValue();
                if (trade.getMetrics().getProfitLoss() == null
                        || trade.getMetrics().getProfitLoss().doubleValue() > maxPL) {
                    return false;
                }
            }
        }
        // Instrument filters (option type, strike range, expiry, etc.)
        if (config.getInstrumentFilters() != null
                && trade.getInstrumentInfo() != null
                && trade.getInstrumentInfo().getDerivativeInfo() != null) {
            DerivativeInfo derivativeInfo = trade.getInstrumentInfo().getDerivativeInfo();
            if (config.getInstrumentFilters().get("optionType") != null) {
                String optionType = config.getInstrumentFilters().get("optionType").toString();
                Boolean isCall = derivativeInfo.getIsCall();
                if (isCall == null) {
                    return false;
                }
                if (!((isCall ? "CE" : "PE").equals(optionType))) {
                    return false;
                }
            }
            if (config.getInstrumentFilters().get("minStrike") != null
                    && derivativeInfo.getStrikePrice() != null) {
                Double minStrike = ((Number) config.getInstrumentFilters().get("minStrike")).doubleValue();
                if (derivativeInfo.getStrikePrice().doubleValue() < minStrike) {
                    return false;
                }
            }
            if (config.getInstrumentFilters().get("maxStrike") != null
                    && derivativeInfo.getStrikePrice() != null) {
                Double maxStrike = ((Number) config.getInstrumentFilters().get("maxStrike")).doubleValue();
                if (derivativeInfo.getStrikePrice().doubleValue() > maxStrike) {
                    return false;
                }
            }
        }
        return true;
    }




    private List<TradeDetails> applySortingWithPageable(List<TradeDetails> trades,
            org.springframework.data.domain.Pageable pageable) {
        if (pageable == null || pageable.getSort().isUnsorted() || trades.isEmpty()) {
            return trades;
        }

        return trades.stream()
                .sorted(createComparatorFromSort(pageable.getSort()))
                .collect(Collectors.toList());
    }

    private java.util.Comparator<TradeDetails> createComparatorFromSort(org.springframework.data.domain.Sort sort) {
        java.util.Comparator<TradeDetails> comparator = null;

        for (org.springframework.data.domain.Sort.Order order : sort) {
            java.util.Comparator<TradeDetails> fieldComparator = createComparatorForField(order.getProperty(),
                    order.isDescending());
            if (comparator == null) {
                comparator = fieldComparator;
            } else {
                comparator = comparator.thenComparing(fieldComparator);
            }
        }

        return comparator != null ? comparator : (t1, t2) -> 0;
    }

    private java.util.Comparator<TradeDetails> createComparatorForField(String field, boolean descending) {
        java.util.Comparator<TradeDetails> comparator = switch (field.toLowerCase()) {
            case "entrydate", "tradedate", "entrytimestamp" -> java.util.Comparator.comparing(
                    t -> t.getEntryInfo() != null ? t.getEntryInfo().getTimestamp() : null,
                    java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
            case "exitdate", "exittimestamp" -> java.util.Comparator.comparing(
                    t -> t.getExitInfo() != null ? t.getExitInfo().getTimestamp() : null,
                    java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
            case "profitloss", "pnl" -> java.util.Comparator.comparing(
                    t -> t.getMetrics() != null ? t.getMetrics().getProfitLoss() : null,
                    java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
            case "symbol" -> java.util.Comparator.comparing(
                    t -> t.getSymbol() != null ? t.getSymbol() : "",
                    java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
            case "status" -> java.util.Comparator.comparing(
                    t -> t.getStatus() != null ? t.getStatus().name() : "",
                    java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
            case "strategy" -> java.util.Comparator.comparing(
                    t -> t.getStrategy() != null ? t.getStrategy() : "",
                    java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
            case "holdingtimehours", "holdingtime" -> java.util.Comparator.comparing(
                    t -> t.getMetrics() != null ? t.getMetrics().getHoldingTimeHours() : null,
                    java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
            default -> java.util.Comparator.comparing(
                    t -> t.getEntryInfo() != null ? t.getEntryInfo().getTimestamp() : null,
                    java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
        };

        return descending ? comparator.reversed() : comparator;
    }

    private PaginationResult applyPaginationWithPageable(List<TradeDetails> trades,
            org.springframework.data.domain.Pageable pageable) {
        if (pageable == null || pageable.isUnpaged()) {
            return new PaginationResult(trades, 0, trades.size(), 1, true, true);
        }

        int totalItems = trades.size();
        int pageNumber = pageable.getPageNumber();
        int pageSize = pageable.getPageSize();

        // Calculate pagination
        int totalPages = (int) Math.ceil((double) totalItems / pageSize);
        int startIndex = (int) pageable.getOffset();
        int endIndex = Math.min(startIndex + pageSize, totalItems);

        // Handle out of bounds
        if (startIndex >= totalItems) {
            return new PaginationResult(
                    Collections.emptyList(),
                    pageNumber,
                    pageSize,
                    totalPages,
                    pageNumber == 0,
                    true);
        }

        List<TradeDetails> paginatedTrades = trades.subList(startIndex, endIndex);

        return new PaginationResult(
                paginatedTrades,
                pageNumber,
                pageSize,
                totalPages,
                pageNumber == 0,
                pageNumber >= totalPages - 1);
    }

    private static class PaginationResult {
        final List<TradeDetails> trades;
        final int page;
        final int size;
        final int totalPages;
        final boolean isFirst;
        final boolean isLast;

        PaginationResult(List<TradeDetails> trades, int page, int size, int totalPages,
                boolean isFirst, boolean isLast) {
            this.trades = trades;
            this.page = page;
            this.size = size;
            this.totalPages = totalPages;
            this.isFirst = isFirst;
            this.isLast = isLast;
        }
    }

    private FilterTradeDetailsResponse buildFilterResponse(
            List<TradeDetails> trades,
            long totalCount,
            FilterTradeDetailsRequest filter,
            String appliedFilterName,
            PaginationResult paginationResult) {

        return FilterTradeDetailsResponse.builder()
                .trades(trades)
                .totalCount(totalCount)
                .appliedFilterName(appliedFilterName)
                .filterSummary(buildFilterSummary(filter))
                .page(paginationResult != null ? paginationResult.page : null)
                .size(paginationResult != null ? paginationResult.size : null)
                .totalPages(paginationResult != null ? paginationResult.totalPages : null)
                .isFirst(paginationResult != null ? paginationResult.isFirst : null)
                .isLast(paginationResult != null ? paginationResult.isLast : null)
                .build();
    }

    private FilterTradeDetailsResponse.FilterSummary buildFilterSummary(FilterTradeDetailsRequest filter) {
        if (filter.getMetricsConfig() == null) {
            return FilterTradeDetailsResponse.FilterSummary.builder().build();
        }

        am.trade.common.models.MetricsFilterConfig config = filter.getMetricsConfig();

        String dateRange = null;
        if (config.getDateRange() != null) {
            Object startDate = config.getDateRange().get("startDate");
            Object endDate = config.getDateRange().get("endDate");
            dateRange = String.format("%s to %s",
                    startDate != null ? startDate : "any",
                    endDate != null ? endDate : "any");
        }

        String profitLossRange = null;
        if (config.getProfitLossFilters() != null) {
            Object minPL = config.getProfitLossFilters().get("minProfitLoss");
            Object maxPL = config.getProfitLossFilters().get("maxProfitLoss");
            if (minPL != null || maxPL != null) {
                profitLossRange = String.format("%s to %s",
                        minPL != null ? minPL : "any",
                        maxPL != null ? maxPL : "any");
            }
        }

        String holdingTimeRange = null;
        if (config.getTradeCharacteristics() != null) {
            Object minHours = config.getTradeCharacteristics().get("minHoldingTimeHours");
            Object maxHours = config.getTradeCharacteristics().get("maxHoldingTimeHours");
            if (minHours != null || maxHours != null) {
                holdingTimeRange = String.format("%s to %s hours",
                        minHours != null ? minHours : "any",
                        maxHours != null ? maxHours : "any");
            }
        }

        // Extract statuses from trade characteristics
        List<String> statuses = null;
        if (config.getTradeCharacteristics() != null &&
                config.getTradeCharacteristics().get("statuses") != null) {
            @SuppressWarnings("unchecked")
            List<String> statusList = (List<String>) config.getTradeCharacteristics().get("statuses");
            statuses = statusList;
        }

        // Extract strategies from trade characteristics
        List<String> strategies = null;
        if (config.getTradeCharacteristics() != null &&
                config.getTradeCharacteristics().get("strategies") != null) {
            @SuppressWarnings("unchecked")
            List<String> strategyList = (List<String>) config.getTradeCharacteristics().get("strategies");
            strategies = strategyList;
        }

        return FilterTradeDetailsResponse.FilterSummary.builder()
                .portfolioIds(config.getPortfolioIds())
                .symbols(config.getInstruments())
                .statuses(statuses)
                .dateRange(dateRange)
                .strategies(strategies)
                .profitLossRange(profitLossRange)
                .holdingTimeRange(holdingTimeRange)
                .build();
    }

    @Override
    @org.springframework.cache.annotation.CacheEvict(cacheNames = {"analyticsCache", "portfolioSummary", "tradeSummaryCache"}, allEntries = true)
    public am.trade.common.models.PortfolioModel recalculatePortfolio(String portfolioId, String userId) {
        log.info("Service: Manually recalculating all metrics for portfolio: {} for user: {}", portfolioId, userId);

        // 1. Fetch ALL trades for this portfolio and enforce ISIN resolution via TradeManagementService
        List<TradeDetails> allTrades = tradeManagementService.getAllTradesByTradePortfolioId(portfolioId);
        log.info("Found {} historical trades to process for portfolio {}", allTrades.size(), portfolioId);

        // 2. Save the newly enriched trades back to the database to fix stale ISIN symbols permanently
        if (allTrades != null && !allTrades.isEmpty()) {
            tradeDetailsService.saveAllTradeDetails(allTrades);
        }

        // 3. Trigger the synchronous processing for all these trades
        // This will rebuild the PortfolioMetrics from scratch
        tradeProcessingService.processTradeDetailsWithObjects(allTrades, portfolioId, userId);
        TradeReadSnapshotCache.invalidateUser(cacheManager, userId);

        // 4. Fetch the updated portfolio to get its name
        am.trade.common.models.PortfolioModel updatedPortfolio = portfolioPersistenceService.findByPortfolioId(portfolioId)
                .orElseThrow(() -> new am.trade.exceptions.TradeException("Portfolio not found with ID: " + portfolioId,
                        org.springframework.http.HttpStatus.NOT_FOUND));

        // 5. Publish a REPLACE_ALL event to am-portfolio-service so its holdings are wiped and replaced
        // with the newly corrected symbols
        publishBulkPortfolioSyncEvent(portfolioId, updatedPortfolio.getName(), userId, allTrades, "REPLACE_ALL");

        return updatedPortfolio;
    }

    @Override
    public void publishBulkPortfolioSyncEvent(String portfolioId, String portfolioName, String userId, List<TradeDetails> trades, String action) {
        if ((trades == null || trades.isEmpty()) && !List.of("CREATE", "UPDATE", "DELETE", "DELETE_PORTFOLIO", "REPLACE_ALL").contains(action)) {
            return;
        }

        List<TradeDetails> safeTrades = trades != null ? trades : Collections.emptyList();

        // Resolve + persist only for live sync. DELETE / DELETE_PORTFOLIO must not re-insert
        // rows that were already removed from Mongo (same bug as single-trade DELETE).
        boolean isDeleteAction = "DELETE".equalsIgnoreCase(action) || "DELETE_PORTFOLIO".equalsIgnoreCase(action);
        if (!safeTrades.isEmpty() && !isDeleteAction) {
            portfolioSyncInstrumentResolver.resolveForSync(safeTrades);
            try {
                tradeDetailsService.saveAllTradeDetails(safeTrades);
            } catch (Exception ex) {
                log.warn("Failed to persist resolved symbols before bulk portfolio sync: {}", ex.getMessage());
            }
        }

        List<am.trade.models.kafka.EquityPosition> equities = new java.util.ArrayList<>();
        String brokerType = "OTHER";

        String equityAction = "DELETE_PORTFOLIO".equals(action) ? "DELETE" : action;

        for (TradeDetails trade : safeTrades) {
            // Already resolved above — build without re-calling market-data per row
            am.trade.models.kafka.EquityPosition equity = buildEquityPositionWithoutResolve(trade, equityAction);
            equities.add(equity);

            if ("OTHER".equals(brokerType) && trade.getTradeExecutions() != null && !trade.getTradeExecutions().isEmpty()) {
                am.trade.common.models.TradeModel execution = trade.getTradeExecutions().get(0);
                if (execution != null && execution.getBasicInfo() != null
                        && execution.getBasicInfo().getBrokerType() != null) {
                    brokerType = execution.getBasicInfo().getBrokerType().name();
                }
            }
        }

        // Use the passed portfolioName directly
        
        am.trade.models.kafka.PortfolioSyncEvent syncEvent = am.trade.models.kafka.PortfolioSyncEvent.builder()
                .id(portfolioId)
                .portfolioId(portfolioName)
                .action(action)
                .deleteAllTrades("DELETE".equals(action) || "DELETE_PORTFOLIO".equals(action))
                .brokerType(brokerType)
                .userId(userId)
                .portfolioKind(resolvePortfolioKind(portfolioId))
                .equities(equities)
                .timestamp(java.time.LocalDateTime.now())
                .build();

        log.info("Publishing bulk portfolio sync event for portfolioId: {} with {} trades, action: {}", portfolioId, safeTrades.size(), action);
        try {
            // NOTE: publishHoldingUpdate is @Async — this call returns immediately after dispatching
            // to the executor. Actual Kafka send results (success/failure) are handled asynchronously
            // inside KafkaProducerService.sendToKafka() via CompletableFuture.whenComplete.
            // This catch block only fires for dispatch-level failures (e.g. thread pool exhaustion,
            // NPE in argument setup) — not for Kafka broker-level send failures.
            // We intentionally do NOT throw here: the trade recalculation has already committed
            // to the database and rolling it back via a 500 would leave the caller in a false-failure
            // state. Kafka delivery failure is logged asynchronously and can be retried separately.
            tradeHoldingEventPublisher.publishHoldingUpdate(syncEvent);
        } catch (Exception e) {
            log.error("Failed to dispatch portfolio sync event to async executor for portfolio: {}. " +
                    "Trade data was saved successfully. Kafka event delivery should be retried manually. Error: {}",
                    portfolioId, e.getMessage(), e);
        }
    }

    private am.trade.models.kafka.EquityPosition buildEquityPosition(TradeDetails trade, String equityAction) {
        portfolioSyncInstrumentResolver.resolveForSync(trade);
        return buildEquityPositionWithoutResolve(trade, equityAction);
    }

    private am.trade.models.kafka.EquityPosition buildEquityPositionWithoutResolve(TradeDetails trade, String equityAction) {
        String assetType = trade.getInstrumentInfo() != null && trade.getInstrumentInfo().getSegment() != null
                ? trade.getInstrumentInfo().getSegment().name() : "EQUITY";
        String isin = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getIsin() : null;
        String name = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getDescription() : null;
        java.math.BigDecimal entryQuantity = trade.getEntryInfo() != null && trade.getEntryInfo().getQuantity() != null
                ? java.math.BigDecimal.valueOf(trade.getEntryInfo().getQuantity()) : java.math.BigDecimal.ZERO;
        java.math.BigDecimal entryPrice = trade.getEntryInfo() != null && trade.getEntryInfo().getPrice() != null
                ? trade.getEntryInfo().getPrice() : java.math.BigDecimal.ZERO;
        java.math.BigDecimal investmentValue = entryQuantity.multiply(entryPrice);
        boolean hasExitInfo = trade.getExitInfo() != null && trade.getExitInfo().getQuantity() != null;
        String tradeStatus;
        if (!hasExitInfo) {
            tradeStatus = "OPEN";
        } else if (trade.getStatus() != null) {
            tradeStatus = trade.getStatus().name();
        } else {
            log.warn("Trade {} has exitInfo but no status set. Defaulting tradeStatus to OPEN in Kafka event.", trade.getTradeId());
            tradeStatus = "OPEN";
        }
        java.math.BigDecimal sellQuantity = null, sellPrice = null, saleValue = null, profitLoss = null;
        if (hasExitInfo) {
            sellQuantity = java.math.BigDecimal.valueOf(trade.getExitInfo().getQuantity());
            sellPrice = trade.getExitInfo().getPrice() != null ? trade.getExitInfo().getPrice() : java.math.BigDecimal.ZERO;
            saleValue = sellPrice.multiply(sellQuantity);
            java.math.BigDecimal proportionalCost = entryQuantity.compareTo(java.math.BigDecimal.ZERO) != 0
                    ? investmentValue.multiply(sellQuantity).divide(entryQuantity, 2, java.math.RoundingMode.HALF_UP) : java.math.BigDecimal.ZERO;
            profitLoss = saleValue.subtract(proportionalCost);
        }
        return am.trade.models.kafka.EquityPosition.builder().symbol(trade.getSymbol()).assetType(assetType)
                .quantity(entryQuantity).avgBuyingPrice(entryPrice).investmentValue(investmentValue)
                .sellQuantity(sellQuantity).sellPrice(sellPrice).saleValue(saleValue).profitLoss(profitLoss)
                .action(equityAction).tradeStatus(tradeStatus).isin(isin).name(name).build();
    }

    private String resolvePortfolioKind(String portfolioId) {
        return portfolioPersistenceService.findByPortfolioId(portfolioId)
                .map(p -> p.getKind() != null ? p.getKind() : "BROKER")
                .orElse("BROKER");
    }

    private static am.trade.common.models.TradeMetrics recomputeServerMetricsIfClosed(TradeDetails trade) {
        if (trade == null || !trade.isClosedRealizedTrade()) {
            return null;
        }
        return am.trade.services.service.impl.TradeProcessingServiceImpl.computeRealizedTradeMetrics(
                trade.getEntryInfo(), trade.getExitInfo(), trade.getTradePositionType());
    }
}
