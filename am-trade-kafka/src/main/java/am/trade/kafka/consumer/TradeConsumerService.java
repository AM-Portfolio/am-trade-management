package am.trade.kafka.consumer;

import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;

import am.trade.kafka.model.TradeUpdateEvent;
import am.trade.kafka.service.KafkaIdempotencyService;

import am.trade.services.service.PortfolioSyncInstrumentResolver;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.TradeProcessingService;
import am.trade.services.cache.TradeReadSnapshotCache;
import am.trade.services.publisher.TradeHoldingEventPublisher;
import am.trade.common.models.TradeDetails;
import am.trade.models.enums.TradeStatus;

import com.fasterxml.jackson.databind.ObjectMapper;

@Slf4j
@Service
@ConditionalOnProperty(name = "am.trade.kafka.trade.consumer.enabled", havingValue = "true", matchIfMissing = false)
public class TradeConsumerService {

    /**
     * The actual topic name resolved from application-kafka.yml.
     * Cannot use @RequiredArgsConstructor here because @Value fields
     * must be injected by Spring, not passed through a constructor.
     */

    @Value("${am.trade.kafka.trade.topic:am-trade}")
    private String topicName;

    @Value("${am.trade.kafka.trade.consumer-group-id:am-trade-group}")
    private String consumerGroupId;

    private final ObjectMapper objectMapper;
    private final TradeProcessingService tradeProcessingService;
    private final TradeDetailsService tradeDetailsService;
    /**
     * Publisher that sends TradeHoldingEvents to the am-holding-update topic.
     * Portfolio listens to this topic to recalculate holdings after each trade.
     */
    private final TradeHoldingEventPublisher tradeHoldingEventPublisher;
    private final PortfolioSyncInstrumentResolver portfolioSyncInstrumentResolver;
    
    /**
     * Idempotency guard — prevents duplicate processing when Kafka redelivers messages.
     * See {@link KafkaIdempotencyService} for the full explanation.
     */
    private final KafkaIdempotencyService kafkaIdempotencyService;
    private org.springframework.cache.CacheManager cacheManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCacheManager(org.springframework.cache.CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }


    public TradeConsumerService(ObjectMapper objectMapper,
                                TradeProcessingService tradeProcessingService,
                                TradeDetailsService tradeDetailsService,
                                TradeHoldingEventPublisher tradeHoldingEventPublisher,
                                PortfolioSyncInstrumentResolver portfolioSyncInstrumentResolver,
                                KafkaIdempotencyService kafkaIdempotencyService) {
        this.objectMapper = objectMapper;
        this.tradeProcessingService = tradeProcessingService;
        this.tradeDetailsService = tradeDetailsService;
        this.tradeHoldingEventPublisher = tradeHoldingEventPublisher;
        this.portfolioSyncInstrumentResolver = portfolioSyncInstrumentResolver;
        this.kafkaIdempotencyService = kafkaIdempotencyService;
    }

    @KafkaListener(topics = "${am.trade.kafka.trade.topic}", 
                  groupId = "${am.trade.kafka.trade.consumer-group-id}",
                  containerFactory = "kafkaListenerContainerFactory")
    public void consume(String message, Acknowledgment acknowledgment) throws Exception {
        log.info("Received message: {}", message);

        // Step 1: Deserialize first so we can extract the message ID for the idempotency check.
        // If this throws (bad JSON), we let it propagate — the DefaultErrorHandler will retry
        // and eventually route the broken message to the DLT topic.
        TradeUpdateEvent event = objectMapper.readValue(message, TradeUpdateEvent.class);
        log.info("Converted to event: {}", event);

        // Step 2: Idempotency check.
        // If this message ID has already been successfully processed (e.g., Kafka redelivery),
        // we skip it and acknowledge immediately. No duplicate trades.
        String messageId = event.getId() != null ? event.getId().toString() : null;
        // Use the @Value-injected fields — NOT hardcoded placeholder strings
        String topic = topicName;
        String groupId = consumerGroupId;

        if (messageId != null && kafkaIdempotencyService.isAlreadyProcessed(messageId)) {
            log.warn("Duplicate trade event detected — skipping. eventId: {}, userId: {}",
                    messageId, event.getUserId());
            acknowledgment.acknowledge();
            return;
        }

        // Step 3: Process the event — business logic lives here.
        // Any exception here will propagate to the DefaultErrorHandler which will:
        //   a) Retry up to 3 times (1 second apart)
        //   b) After all retries fail: publish to the .DLT topic and commit the offset
        try {
            processMessage(event);
            TradeReadSnapshotCache.invalidateUser(cacheManager, event.getUserId());
        } catch (Exception e) {
            log.error("Failed processing trade eventId={} userId={} portfolioId={}: {}",
                    messageId, event.getUserId(), event.getPortfolioId(), e.toString(), e);
            throw e;
        }

        // Step 4: Mark as processed AFTER successful processing.
        // This order matters: if we marked it BEFORE processing and then crashed,
        // we would permanently lose this trade (marked as done but never actually saved).
        if (messageId != null) {
            kafkaIdempotencyService.markAsProcessed(messageId, topic, groupId);
        }

        // Step 5: Acknowledge the message (commit the Kafka offset).
        acknowledgment.acknowledge();
        log.info("Trade event processed and acknowledged successfully. eventId: {}", messageId);
    }

    private void processMessage(TradeUpdateEvent event) {
        if (event.getUserId() == null || event.getUserId().isBlank()) {
            throw new IllegalArgumentException("TradeUpdateEvent missing userId — cannot import trades without an owner");
        }
        log.info("Processing trade update event with {} trades for user: {}", event.getTrades().size(), event.getUserId());

        String portfolioId = event.getPortfolioId();
        if (portfolioId == null || portfolioId.isBlank()) {
            portfolioId = event.getId() != null ? event.getId().toString() : java.util.UUID.randomUUID().toString();
            log.warn("Trade event had null portfolioId — using fallback portfolioId={} for eventId={}",
                    portfolioId, event.getId());
        }

        // Step 1: Convert raw TradeModels to TradeDetails and persist them
        List<TradeDetails> tradeDetails = tradeProcessingService.processTradeModels(
                event.getTrades(), portfolioId, event.getUserId());
        List<TradeDetails> savedTrades = tradeDetailsService.saveAllTradeDetails(tradeDetails);

        // Re-imports may produce corrected cycles for already-seen source executions.
        // Remove superseded legacy/random-ID cycles only after the replacement rows save.
        List<String> sourceExecutionIds = event.getTrades().stream()
                .filter(java.util.Objects::nonNull)
                .map(t -> t.getBasicInfo() != null ? t.getBasicInfo().getTradeId() : null)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .collect(Collectors.toList());
        List<String> sourceOrderIds = event.getTrades().stream()
                .filter(java.util.Objects::nonNull)
                .map(t -> t.getBasicInfo() != null ? t.getBasicInfo().getOrderId() : null)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .collect(Collectors.toList());
        if ((!sourceExecutionIds.isEmpty() || !sourceOrderIds.isEmpty()) && !savedTrades.isEmpty()) {
            tradeDetailsService.deleteSupersededImportedCycles(
                    portfolioId, event.getUserId(), sourceExecutionIds, sourceOrderIds,
                    savedTrades.stream().map(TradeDetails::getTradeId).filter(java.util.Objects::nonNull)
                            .collect(Collectors.toList()));
        }

        // Step 2: Run portfolio aggregation (e.g., compute net position per symbol)
        tradeProcessingService.processTradeDetails(
            savedTrades.stream().map(TradeDetails::getTradeId).collect(Collectors.toList()),
            portfolioId,
            event.getUserId()
        );

        // Step 3: Notify Portfolio service via am-portfolio-update topic.
        // Portfolio expects a batch synchronization payload (PortfolioSyncEvent)
        // containing all the relevant equities.

        Map<String, TradeDetails> latestTradePerSymbol = savedTrades.stream()
            // Portfolio holdings are a snapshot of current positions, not realized history.
            .filter(t -> TradeStatus.OPEN.equals(t.getStatus()))
            .filter(TradeConsumerService::hasOpenQuantity)
            .filter(t -> t.getSymbol() != null)
            .collect(Collectors.toMap(
                TradeDetails::getSymbol,
                t -> t,
                (existing, replacement) -> replacement
            ));

        List<TradeDetails> snapshotTrades = new java.util.ArrayList<>(latestTradePerSymbol.values());
        portfolioSyncInstrumentResolver.resolveForSync(snapshotTrades);
        try {
            tradeDetailsService.saveAllTradeDetails(snapshotTrades);
        } catch (Exception ex) {
            log.warn("Failed to persist resolved symbols before batch holding update: {}", ex.getMessage());
        }

        List<am.trade.models.kafka.EquityPosition> equities = snapshotTrades.stream()
            .map(trade -> {
                int entryQuantity = trade.getEntryInfo() != null && trade.getEntryInfo().getQuantity() != null
                    ? trade.getEntryInfo().getQuantity() : 0;
                int exitedQuantity = trade.getExitInfo() != null && trade.getExitInfo().getQuantity() != null
                    ? trade.getExitInfo().getQuantity() : 0;
                BigDecimal quantity = BigDecimal.valueOf(Math.max(0, entryQuantity - exitedQuantity));

                BigDecimal price = trade.getEntryInfo() != null && trade.getEntryInfo().getPrice() != null
                    ? trade.getEntryInfo().getPrice()
                    : BigDecimal.ZERO;

                String assetType = trade.getInstrumentInfo() != null && trade.getInstrumentInfo().getSegment() != null 
                    ? trade.getInstrumentInfo().getSegment().name() 
                    : "EQUITY";

                String isin = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getIsin() : null;
                String name = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getDescription() : null;

                return am.trade.models.kafka.EquityPosition.builder()
                    .symbol(trade.getSymbol())
                    .assetType(assetType)
                    .quantity(quantity)
                    .avgBuyingPrice(price)
                    .investmentValue(price.multiply(quantity))
                    .isin(isin)
                    .name(name)
                    // Snapshot sync — portfolio treats missing action as full replace;
                    // set BUY so incremental path also applies if snapshot branch is absent.
                    .action("BUY")
                    .sector(null)
                    .industry(null)
                    .marketCap(null)
                    .build();
            })
            .collect(Collectors.toList());

        try {
            am.trade.models.kafka.PortfolioSyncEvent syncEvent = am.trade.models.kafka.PortfolioSyncEvent.builder()
                .id(portfolioId)
                // This event is a complete holdings snapshot. REPLACE_ALL also clears
                // stale am-portfolio holdings when every imported trade has been sold.
                .action("REPLACE_ALL")
                .brokerType(event.getBrokerType() != null ? event.getBrokerType().name() : "UNKNOWN")
                .userId(event.getUserId())
                .equities(equities)
                .timestamp(LocalDateTime.now())
                .build();

            log.info("Publishing batch holding update to Portfolio with {} equities. userId: {}",
                     equities.size(), event.getUserId());
                     
            tradeHoldingEventPublisher.publishHoldingUpdate(syncEvent);

        } catch (Exception e) {
            log.error("Failed to publish batch holding update. Trades are still saved.", e);
        }

        log.info("Successfully processed {} trades and notified Portfolio. portfolioId: {}",
                 savedTrades.size(), portfolioId);
    }

    private static boolean hasOpenQuantity(TradeDetails trade) {
        if (trade.getEntryInfo() == null || trade.getEntryInfo().getQuantity() == null) {
            return false;
        }
        int entryQuantity = trade.getEntryInfo().getQuantity();
        int exitQuantity = trade.getExitInfo() != null && trade.getExitInfo().getQuantity() != null
                ? trade.getExitInfo().getQuantity() : 0;
        return entryQuantity > exitQuantity;
    }
}
