package am.trade.dashboard.service.metrics.preprocessor.impl;

import am.trade.common.models.TradeDetails;
import am.trade.dashboard.service.metrics.preprocessor.TradeDataPreprocessor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Preprocessor that validates trade data and filters out invalid trades.
 * This ensures that only valid trades are used for metric calculations.
 */
@Component
@Slf4j
public class DataValidationPreprocessor implements TradeDataPreprocessor {

    @Override
    public List<TradeDetails> process(List<TradeDetails> trades) {
        if (trades == null || trades.isEmpty()) {
            return trades;
        }
        
        log.debug("Validating {} trades", trades.size());
        
        List<TradeDetails> validTrades = trades.stream()
                .filter(this::isValidTrade)
                .collect(Collectors.toList());
        
        int invalidCount = trades.size() - validTrades.size();
        if (invalidCount > 0) {
            log.warn("Filtered out {} invalid trades", invalidCount);
        }
        
        return validTrades;
    }
    
    /**
     * Check if a trade is a closed/realized trade with valid profit/loss and entry/exit data.
     * Unsold (OPEN) holdings must never enter realized performance calculations.
     */
    private boolean isValidTrade(TradeDetails trade) {
        if (trade == null || !trade.isClosedRealizedTrade()) {
            return false;
        }
        if (trade.getMetrics() == null || trade.getMetrics().getProfitLoss() == null) {
            return false;
        }
        return trade.getEntryInfo() != null;
    }
    
    @Override
    public int getOrder() {
        // Execute this preprocessor first
        return 0;
    }
}
