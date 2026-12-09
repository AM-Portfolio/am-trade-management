package am.trade.services.service;

import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeModel;

import java.util.List;

/**
 * Service interface for processing trade executions into complete trades
 * and calculating trade metrics
 */
public interface TradeProcessingService {
    
    /**
     * Process a list of trade executions (buy/sell orders) into complete trades
     * A complete trade is formed when a position is squared off (buy followed by sell or vice versa)
     * 
     * @param trades List of trades to process
     * @param portfolioId The portfolio ID
     * @param userId Owner of the trades (required for user-scoped holdings/trade queries)
     * @return List of complete trades with WIN, LOSS, or OPEN status
     */
    List<TradeDetails> processTradeModels(List<TradeModel> trades, String portfolioId, String userId);

    /**
     * Process a list of trade executions (buy/sell orders) into complete trades
     * A complete trade is formed when a position is squared off (buy followed by sell or vice versa)
     * 
     * @param trades List of trades to process
     * @param portfolioId The portfolio ID
     * @return List of complete trades with WIN, LOSS, or OPEN status
     */
    void processTradeDetails(List<String> tradeIds, String portfolioId, String userId);
    
    /**
     * Process trade details and update portfolio metrics using objects directly
     * 
     * @param trades List of trade detail objects
     * @param portfolioId The portfolio ID
     * @param userId The user ID
     */
    void processTradeDetailsWithObjects(List<TradeDetails> trades, String portfolioId, String userId);
    
    /**
     * Apply delta updates atomically to a portfolio for new trades
     */
    void applyTradesDelta(List<TradeDetails> trades, String portfolioId, String userId);

    /**
     * Apply delta updates atomically for an updated trade (reversing old contribution)
     */
    void applyTradeUpdateDelta(TradeDetails oldTrade, TradeDetails newTrade, String portfolioId, String userId);

    /** Apply the net counter and P&L changes once for the given OMS sell revision. */
    void applyOmsSellTradeChanges(String portfolioId, List<TradeDetails> before, List<TradeDetails> after, long revision);
    
    /**
     * Get the current status of an open position
     * 
     * @param symbol The trading symbol
     * @param portfolioId The portfolio ID
     * @return Current position details or null if no open position
     */
    TradeDetails getCurrentPosition(String symbol, String portfolioId);
}
