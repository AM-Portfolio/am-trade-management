package am.trade.kafka.service;

import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.PortfolioModel;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import am.trade.kafka.model.OmsFillEvent;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.models.kafka.EquityPosition;
import am.trade.models.kafka.PortfolioSyncEvent;
import am.trade.services.cache.TradeReadSnapshotCache;
import am.trade.services.publisher.TradeHoldingEventPublisher;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.PortfolioSyncInstrumentResolver;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.TradeProcessingService;
import am.trade.services.service.impl.TradeProcessingServiceImpl;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class OmsFillJournalService {

    private final PortfolioPersistenceService portfolioPersistenceService;
    private final TradeDetailsService tradeDetailsService;
    private final TradeProcessingService tradeProcessingService;
    private final TradeHoldingEventPublisher tradeHoldingEventPublisher;
    private final PortfolioSyncInstrumentResolver portfolioSyncInstrumentResolver;
    private final CacheManager cacheManager;
    private final OmsSellJournal sellJournal;

    @CacheEvict(cacheNames = {"analyticsCache", "portfolioSummary", "tradeSummaryCache"}, allEntries = true)
    public void apply(OmsFillEvent fill) {
        if (fill == null || fill.getOrderId() == null || fill.getId() == null) {
            return;
        }
        PortfolioModel portfolio = portfolioPersistenceService.findByPortfolioId(fill.getId()).orElse(null);
        if (portfolio == null || fill.getOwnerId() == null || !fill.getOwnerId().equals(portfolio.getOwnerId())) {
            log.warn("fill_owner_mismatch orderId={} ownerId={}", fill.getOrderId(), fill.getOwnerId());
            return;
        }
        String action = fill.getAction() == null ? "BUY" : fill.getAction().toUpperCase();
        if ("SELL".equals(action)) {
            String receiptId = UUID.nameUUIDFromBytes(
                    ("oms-sell:" + fill.getId() + ":" + fill.getOrderId()).getBytes(StandardCharsets.UTF_8)).toString();
            sellJournal.apply(fill.getId(), receiptId, () -> planSell(fill, portfolio, receiptId));
        } else if (tradeDetailsService.findBySourceOrderId(fill.getOrderId()).isEmpty()) {
            applyBuy(fill, portfolio);
        }
        TradeReadSnapshotCache.invalidateUser(cacheManager, fill.getOwnerId());
    }

    private void applyBuy(OmsFillEvent fill, PortfolioModel portfolio) {
        int qty = qty(fill);
        BigDecimal price = price(fill);
        TradeDetails trade = TradeDetails.builder()
                .tradeId(UUID.randomUUID().toString())
                .sourceOrderId(fill.getOrderId())
                .portfolioId(fill.getId())
                .symbol(fill.getSymbol())
                .userId(fill.getOwnerId())
                .status(TradeStatus.OPEN)
                .tradePositionType(TradePositionType.LONG)
                .tags(List.of("PAPER"))
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(ts(fill.getTimestamp()))
                        .price(price)
                        .quantity(qty)
                        .totalValue(price.multiply(BigDecimal.valueOf(qty)))
                        .build())
                .build();
        persistBuy(trade, portfolio);
    }

    private OmsSellJournal.Plan planSell(OmsFillEvent fill, PortfolioModel portfolio, String eventId) {
        int remaining = qty(fill);
        BigDecimal fillPrice = price(fill);
        LocalDateTime sellTs = ts(fill.getTimestamp());
        List<TradeDetails> opens = tradeDetailsService
                .findModelsByUserIdAndPortfolioIdAndSymbolInIgnoreCase(
                        fill.getOwnerId(), fill.getId(), List.of(fill.getSymbol())).stream()
                .filter(t -> t.getStatus() == TradeStatus.OPEN)
                .sorted(Comparator.comparing((TradeDetails t) -> t.getEntryInfo() != null
                                && t.getEntryInfo().getTimestamp() != null
                                ? t.getEntryInfo().getTimestamp() : LocalDateTime.MIN)
                        .thenComparing(TradeDetails::getTradeId))
                .toList();
        List<TradeDetails> before = new ArrayList<>();
        List<TradeDetails> after = new ArrayList<>();
        TradeDetails lastSale = null;
        BigDecimal realizedProfit = BigDecimal.ZERO;
        for (TradeDetails open : opens) {
            if (remaining <= 0) {
                break;
            }
            EntryExitInfo entry = open.getEntryInfo();
            EntryExitInfo legacyExit = open.getExitInfo();
            int entryQty = entry != null && entry.getQuantity() != null ? entry.getQuantity() : 0;
            int exited = legacyExit != null && legacyExit.getQuantity() != null ? legacyExit.getQuantity() : 0;
            int openQty = entryQty - exited;
            if (openQty <= 0) {
                continue;
            }

            int take = Math.min(remaining, openQty);
            int remainingOpenQty = openQty - take;
            BigDecimal entryPx = entry.getPrice();
            String lotSource = fill.getOrderId() + "#" + open.getTradeId();
            before.add(TradeDetails.builder().tradeId(open.getTradeId()).status(open.getStatus()).build());
            if (exited > 0) {
                // The legacy exit was already sent to Portfolio when sold.
                after.add(newClosedLot(open, lotSource + "#legacy",
                        copyScaledEntry(entry, exited, entryPx), legacyExit));
            }

            EntryExitInfo exit = EntryExitInfo.builder()
                    .timestamp(sellTs)
                    .price(fillPrice)
                    .quantity(take)
                    .totalValue(fillPrice.multiply(BigDecimal.valueOf(take)))
                    .build();
            EntryExitInfo soldEntry = copyScaledEntry(entry, take, entryPx);
            if (remainingOpenQty == 0) {
                lastSale = open;
                closeLot(lastSale, soldEntry, exit);
            } else {
                lastSale = newClosedLot(open, lotSource, soldEntry, exit);
                open.setEntryInfo(copyScaledEntry(entry, remainingOpenQty, entryPx));
                open.setExitInfo(null);
                open.setMetrics(null);
                after.add(open);
            }
            after.add(lastSale);
            if (lastSale.getMetrics() != null) {
                realizedProfit = realizedProfit.add(lastSale.getMetrics().getProfitLoss());
            }
            remaining -= take;
        }

        if (remaining > 0) {
            log.warn("FIFO SELL leftover qty={} orderId={}", remaining, fill.getOrderId());
        }
        if (lastSale == null) {
            return new OmsSellJournal.Plan(eventId, before, after, null);
        }

        portfolioSyncInstrumentResolver.resolveForSync(lastSale);

        BigDecimal soldQuantity = BigDecimal.valueOf(qty(fill) - remaining);
        EquityPosition equity = EquityPosition.builder()
                .symbol(lastSale.getSymbol())
                .assetType("EQUITY")
                .sellQuantity(soldQuantity)
                .sellPrice(fillPrice)
                .saleValue(soldQuantity.multiply(fillPrice))
                .profitLoss(realizedProfit)
                .action("SELL")
                .isin(lastSale.getInstrumentInfo() != null ? lastSale.getInstrumentInfo().getIsin() : null)
                .name(lastSale.getInstrumentInfo() != null ? lastSale.getInstrumentInfo().getDescription() : null)
                .build();
        PortfolioSyncEvent update = holdingUpdate(portfolio, "SELL", equity, sellTs)
                .eventId(eventId)
                .build();
        return new OmsSellJournal.Plan(eventId, before, after, update);
    }

    private static void closeLot(TradeDetails lot, EntryExitInfo entry, EntryExitInfo exit) {
        TradeMetrics metrics = TradeProcessingServiceImpl.computeRealizedTradeMetrics(
                entry, exit, lot.getTradePositionType());
        lot.setEntryInfo(entry);
        lot.setExitInfo(exit);
        lot.setMetrics(metrics);
        int sign = metrics == null ? 0 : metrics.getProfitLoss().signum();
        lot.setStatus(sign > 0 ? TradeStatus.WIN : sign < 0 ? TradeStatus.LOSS : TradeStatus.BREAK_EVEN);
    }

    private static TradeDetails newClosedLot(
            TradeDetails open, String sourceOrderId, EntryExitInfo entry, EntryExitInfo exit) {
        TradeDetails lot = TradeDetails.builder()
                .tradeId(UUID.randomUUID().toString())
                .sourceOrderId(sourceOrderId)
                .portfolioId(open.getPortfolioId())
                .symbol(open.getSymbol())
                .userId(open.getUserId())
                .instrumentInfo(open.getInstrumentInfo())
                .tradePositionType(open.getTradePositionType())
                .tags(open.getTags() != null ? List.copyOf(open.getTags()) : null)
                .strategy(open.getStrategy())
                .notes(open.getNotes())
                .build();
        closeLot(lot, entry, exit);
        return lot;
    }

    private static EntryExitInfo copyScaledEntry(EntryExitInfo orig, int targetQty, BigDecimal entryPx) {
        BigDecimal scaledFees = orig.getFees();
        int origQty = orig.getQuantity() != null ? orig.getQuantity() : 0;
        if (scaledFees != null && origQty > 0 && targetQty != origQty) {
            scaledFees = scaledFees
                    .multiply(BigDecimal.valueOf(targetQty))
                    .divide(BigDecimal.valueOf(origQty), 4, RoundingMode.HALF_UP);
        }
        return EntryExitInfo.builder()
                .timestamp(orig.getTimestamp())
                .price(entryPx)
                .quantity(targetQty)
                .totalValue(entryPx != null ? entryPx.multiply(BigDecimal.valueOf(targetQty)) : null)
                .fees(scaledFees)
                .reason(orig.getReason())
                .build();
    }

    private void persistBuy(TradeDetails trade, PortfolioModel portfolio) {
        portfolioSyncInstrumentResolver.resolveForSync(trade);
        TradeDetails saved = tradeDetailsService.saveTradeDetails(trade);
        tradeProcessingService.applyTradesDelta(List.of(saved), saved.getPortfolioId(), saved.getUserId());

        EquityPosition equity = EquityPosition.builder()
                .symbol(saved.getSymbol())
                .assetType("EQUITY")
                .quantity(BigDecimal.valueOf(saved.getEntryInfo().getQuantity()))
                .avgBuyingPrice(saved.getEntryInfo().getPrice())
                .investmentValue(saved.getEntryInfo().getTotalValue())
                .tradeStatus(saved.getStatus().name())
                .action("BUY")
                .isin(saved.getInstrumentInfo() != null ? saved.getInstrumentInfo().getIsin() : null)
                .name(saved.getInstrumentInfo() != null ? saved.getInstrumentInfo().getDescription() : null)
                .build();
        tradeHoldingEventPublisher.publishHoldingUpdate(
                holdingUpdate(portfolio, "BUY", equity, LocalDateTime.now(MARKET_ZONE)).build());
    }

    private static PortfolioSyncEvent.PortfolioSyncEventBuilder holdingUpdate(
            PortfolioModel portfolio, String action, EquityPosition equity, LocalDateTime timestamp) {
        return PortfolioSyncEvent.builder()
                .id(portfolio.getPortfolioId())
                .portfolioId(portfolio.getName() != null ? portfolio.getName() : portfolio.getPortfolioId())
                .action(action)
                .userId(portfolio.getOwnerId())
                .portfolioKind("PAPER")
                .equities(List.of(equity))
                .timestamp(timestamp);
    }

    private static int qty(OmsFillEvent fill) {
        return new BigDecimal(fill.getQuantity() == null ? "0" : fill.getQuantity()).intValue();
    }

    private static BigDecimal price(OmsFillEvent fill) {
        return new BigDecimal(fill.getPrice() == null ? "0" : fill.getPrice());
    }

    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");

    private static LocalDateTime ts(String value) {
        if (value == null || value.isBlank()) {
            return LocalDateTime.now(MARKET_ZONE);
        }
        try {
            return OffsetDateTime.parse(value).atZoneSameInstant(MARKET_ZONE).toLocalDateTime();
        } catch (Exception e) {
            return LocalDateTime.now(MARKET_ZONE);
        }
    }
}
