package am.trade.services.service;

import am.trade.common.models.TradeDetails;
import am.trade.models.enums.TradeStatus;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Custom repository interface for returning TradeDetails domain models directly
 */
public interface TradeDetailsService {

    Optional<LocalDateTime> findLatestEntryTimestamp(String userId, String portfolioId, List<String> excludedPortfolioIds);
    
    Optional<TradeDetails> findModelById(String id);
    
    Optional<TradeDetails> findModelByTradeId(String tradeId);
    
    void deleteByTradeId(String tradeId);

    void deleteOwnedPortfolioTrades(String portfolioId, String userId);

    /** Remove previously imported cycles that contain any source execution in a re-import. */
    void deleteSupersededImportedCycles(String portfolioId, String userId,
            List<String> executionIds, List<String> orderIds, List<String> currentTradeIds);

    void unassignPortfolioTrades(String portfolioId, String userId);
    
    void deleteByPortfolioId(String portfolioId);
    
    List<TradeDetails> findModelsBySymbol(String symbol);
    
    List<TradeDetails> findModelsByEntryDateBetween(LocalDateTime startDate, LocalDateTime endDate);
    
    List<TradeDetails> findModelsByUserIdAndEntryInfoTimestampBetween(String userId, LocalDateTime startDate, LocalDateTime endDate);
    
    Page<TradeDetails> findModelsByPortfolioId(String portfolioId, Pageable pageable);
    
    List<TradeDetails> findModelsByExitDateBetween(LocalDateTime startDate, LocalDateTime endDate);
    
    List<TradeDetails> findModelsByStatus(TradeStatus status);
    
    List<TradeDetails> findModelsByPortfolioId(String portfolioId);
    List<TradeDetails> findByPortfolioIdAndEntryInfoTimestampBetween(String portfolioId, LocalDateTime startDate, LocalDateTime endDate);
    List<TradeDetails> findByPortfolioIdIn(List<String> portfolioIds);
    
    List<TradeDetails> findModelsByPortfolioIdAndSymbolInIgnoreCase(String portfolioId, List<String> symbols);
    
    List<TradeDetails> findModelsByUserIdAndPortfolioIdAndSymbolInIgnoreCase(String userId, String portfolioId, List<String> symbols);
    
    Page<TradeDetails> findModelsByPortfolioIdAndSymbolInIgnoreCase(String portfolioId, List<String> symbols, Pageable pageable);
    
    Page<TradeDetails> findModelsByUserIdAndPortfolioIdAndSymbolInIgnoreCase(String userId, String portfolioId, List<String> symbols, Pageable pageable);
    
    Page<TradeDetails> findModelsByUserIdAndPortfolioId(String userId, String portfolioId, Pageable pageable);
    
    List<TradeDetails> findModelsBySymbolAndEntryDateBetween(String symbol, LocalDateTime startDate, LocalDateTime endDate);
    
    List<TradeDetails> findModelsBySymbolAndExitDateBetween(String symbol, LocalDateTime startDate, LocalDateTime endDate);
    
    Page<TradeDetails> findModelsBySymbol(String symbol, Pageable pageable);
    
    Page<TradeDetails> findModelsByStatus(TradeStatus status, Pageable pageable);
    
    /**
     * Save a single TradeDetails model to the database
     * @param tradeDetails The trade details model to save
     * @return The saved trade details model with any generated IDs
     */
    TradeDetails saveTradeDetails(TradeDetails tradeDetails);
    
    /**
     * Save a list of TradeDetails models to the database
     * @param tradeDetailsList The list of trade details models to save
     * @return The list of saved trade details models with any generated IDs
     */
    List<TradeDetails> saveAllTradeDetails(List<TradeDetails> tradeDetailsList);

    void saveOmsSellTrades(List<TradeDetails> before, List<TradeDetails> after, long revision);

    Page<TradeDetails> findByFilters(
            String userId,
            List<String> portfolioIds,
            List<String> symbols,
            List<TradeStatus> statuses,
            List<String> strategies,
            LocalDateTime startDate,
            LocalDateTime endDate,
            Pageable pageable);
    
    /**
     * Find trade details by multiple trade IDs in a single database call
     * @param tradeIds List of trade IDs to search for
     * @return List of trade details matching the provided IDs
     */
    List<TradeDetails> findModelsByTradeIds(List<String> tradeIds);

    List<TradeDetails> findOpenModelsByUserIdAndTradeIds(String userId, List<String> tradeIds);
    
    /**
     * Find trade details by portfolio IDs and entry timestamp between given dates
     * @param portfolioIds List of portfolio IDs to search for
     * @param startDate Start date for entry timestamp range
     * @param endDate End date for entry timestamp range
     * @return List of trade details matching the criteria
     */
    List<TradeDetails> findByPortfolioIdInAndEntryInfoTimestampBetween(List<String> portfolioIds, LocalDateTime startDate, LocalDateTime endDate);
    
    List<TradeDetails> findModelsByUserIdAndPortfolioId(String userId, String portfolioId);
    
    List<TradeDetails> findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(String userId, String portfolioId, LocalDateTime startDate, LocalDateTime endDate);

    /**
     * Find trade details by user ID and entry timestamp between given dates
     * @param userId User ID to search for
     * @param startDate Start date for entry timestamp range
     * @param endDate End date for entry timestamp range
     * @return List of trade details matching the criteria
     */
    List<TradeDetails> findByUserIdAndEntryInfoTimestampBetween(String userId, LocalDateTime startDate, LocalDateTime endDate);
    
    /**
     * Find trade details by user ID and symbol with date range filtering
     * @param userId User ID to search for
     * @param symbol Symbol to filter by
     * @param startDate Start date for entry timestamp range (can be null)
     * @param endDate End date for entry timestamp range (can be null)
     * @return List of trade details matching the criteria
     */
    List<TradeDetails> findByUserIdAndSymbolAndDateRange(String userId, String symbol, LocalDateTime startDate, LocalDateTime endDate);
    
    /**
     * Find trade details by user ID and symbol
     * @param userId User ID to search for
     * @param symbol Symbol to filter by
     * @return List of trade details matching the criteria
     */
    List<TradeDetails> findByUserIdAndSymbol(String userId, String symbol);
    
    /**
     * Find trade details by user ID and strategy with date range filtering
     * @param userId User ID to search for
     * @param strategy Strategy to filter by
     * @param startDate Start date for entry timestamp range (can be null)
     * @param endDate End date for entry timestamp range (can be null)
     * @return List of trade details matching the criteria
     */
    List<TradeDetails> findByUserIdAndStrategyAndDateRange(String userId, String strategy, LocalDateTime startDate, LocalDateTime endDate);

    Optional<TradeDetails> findBySourceOrderId(String sourceOrderId);

    List<TradeDetails> findModelsByPortfolioIdAndSymbol(String portfolioId, String symbol);

    /**
     * Assign {@code userId} to trades in a portfolio that were saved without an owner
     * (e.g. older Kafka doc-parser imports). Returns how many documents were updated.
     */
    long backfillMissingUserId(String portfolioId, String userId);
}
