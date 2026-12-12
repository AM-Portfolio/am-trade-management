package am.trade.persistence.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import am.trade.common.models.Attachment;
import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.InstrumentInfo;
import am.trade.common.models.TradeEntryExistReasoning;
import am.trade.common.models.TradeMetrics;
import am.trade.common.models.TradeModel;
import am.trade.common.models.TradePsychologyData;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * MongoDB embedded document for Trade Details
 * This is embedded within the PortfolioEntity
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "trade_details")
@CompoundIndexes({
    // Most common query: userId + portfolioId (used by getTradeDetailsByPortfolio, getAllTradesByPortfolio)
    @CompoundIndex(name = "idx_userId_portfolioId", def = "{'userId': 1, 'portfolioId': 1}"),
    // Date-range queries per user+portfolio (used by calendar analytics, getTradesByDateRange)
    // Descending on timestamp so MongoDB reads newest-first without a sort step
    @CompoundIndex(name = "idx_userId_portfolioId_entryTs", def = "{'userId': 1, 'portfolioId': 1, 'entryInfo.timestamp': -1}"),
    // User-wide date-range queries (used when no portfolioId is provided)
    @CompoundIndex(name = "idx_userId_entryTs", def = "{'userId': 1, 'entryInfo.timestamp': -1}"),
    // Symbol filtering per user+portfolio (used by getTradesBySymbols)
    @CompoundIndex(name = "idx_userId_portfolioId_symbol", def = "{'userId': 1, 'portfolioId': 1, 'symbol': 1}")
})
public class TradeDetailsEntity {
    
    /**
     * MongoDB internal document ID.
     * Keep this separate from tradeId so that Spring Data's
     * findByTradeId() queries a real indexed field, not _id.
     */
    @Id
    private String id;

    /**
     * Business trade ID — unique per trade, used in all application logic.
     * Stored as a separate indexed field so queries like findByTradeId() work correctly.
     */
    @Indexed(unique = true)
    private String tradeId;

    @Indexed(unique = true, sparse = true)
    private String sourceOrderId;

    private Long omsSellRevision;

    @Indexed
    private String portfolioId;

    private InstrumentInfo instrumentInfo;
    
    @Indexed
    private String symbol;
    
    private TradePositionType tradePositionType;
    private TradeStatus status;
    
    // Entry and exit information
    private EntryExitInfo entryInfo;
    private EntryExitInfo exitInfo;

    /** Import/statement LTP when cost basis is unknown (email demat PDFs). */
    private java.math.BigDecimal importMarkPrice;
    
    // Trade metrics
    private TradeMetrics metrics;
    
    // List of trade executions that make up this trade
    private List<TradeModel> tradeExecutions;
    
    // User identification
    @Indexed
    private String userId;
    
    // Trade analysis images (stored as Base64 strings or URLs to image storage)
    private List<Attachment> attachments;
    
    // Trade notes and tags
    private String notes;
    private List<String> tags;
    
    // Trade psychology and behavior data - using common model directly
    private TradePsychologyData psychologyData;
    
    // Trade entry reasoning (technical and fundamental analysis) - using common model directly
    private TradeEntryExistReasoning entryReasoning;

    // Trade exit reasoning (technical and fundamental analysis) - using common model directly
    private TradeEntryExistReasoning exitReasoning;
}
