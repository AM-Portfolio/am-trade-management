package am.trade.api.service.impl;

import am.trade.api.client.MarketDataApiClient;
import am.trade.common.models.InstrumentInfo;
import am.trade.common.models.TradeDetails;
import am.trade.common.util.SchemeMfDisplayNames;
import am.trade.common.util.SchemeMfInstrumentClassifier;
import am.trade.common.util.ValidationUtils;
import am.trade.services.service.PortfolioSyncInstrumentResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Uses the same securities batch-search path as {@code enrichWithLivePrices}.
 * Scheme MF ({@code INF*}) keeps ISIN as book key — never equity market-data tickers.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PortfolioSyncInstrumentResolverImpl implements PortfolioSyncInstrumentResolver {

    private final MarketDataApiClient marketDataApiClient;
    private final ValidationUtils validationUtils;

    @Override
    public void resolveForSync(TradeDetails trade) {
        if (trade == null) {
            return;
        }
        resolveForSync(List.of(trade));
    }

    @Override
    public void resolveForSync(List<TradeDetails> trades) {
        if (trades == null || trades.isEmpty()) {
            return;
        }

        // Heal poisoned equity/bond tickers back to scheme MF ISIN before any MD resolve.
        for (TradeDetails trade : trades) {
            healSchemeMfBookKey(trade);
        }

        Set<TradeDetails> schemeMfTrades = new HashSet<>();
        for (TradeDetails trade : trades) {
            if (isSchemeMfTrade(trade)) {
                applySchemeMfKeepIsin(trade);
                schemeMfTrades.add(trade);
            }
        }

        List<String> isinsToResolve = trades.stream()
                .filter(t -> !schemeMfTrades.contains(t))
                .map(this::extractIsinKey)
                .filter(s -> s != null && validationUtils.isValidIsin(s))
                .distinct()
                .collect(Collectors.toList());

        Map<String, Map<String, String>> resolved = Map.of();
        if (!isinsToResolve.isEmpty()) {
            try {
                Map<String, Map<String, String>> api = marketDataApiClient.resolveTickersByIsins(isinsToResolve);
                resolved = api != null ? api : Map.of();
            } catch (Exception ex) {
                log.warn("ISIN resolve for portfolio sync failed: {}", ex.getMessage());
                resolved = Map.of();
            }
        }

        Set<TradeDetails> isinResolved = new HashSet<>(schemeMfTrades);
        for (TradeDetails trade : trades) {
            if (schemeMfTrades.contains(trade)) {
                continue;
            }
            if (applyResolved(trade, resolved)) {
                isinResolved.add(trade);
            }
        }

        // SYMBOL/NAME canonicalize for broker aliases (IDEA→VODAFONEIDEA) and ISIN misses only.
        // Never NAME-search scheme MF (AMC text → RECLTD / 829REC34 poison).
        applySymbolNameFallback(trades, isinResolved);
    }

    /**
     * If instrument ISIN is scheme MF but symbol was overwritten to an equity/bond ticker,
     * restore identity on {@code isin} and a human Symbol/Company label (not bare INF*).
     */
    private void healSchemeMfBookKey(TradeDetails trade) {
        if (trade == null) {
            return;
        }
        String isin = extractIsinKey(trade);
        String symbol = trade.getSymbol();
        String name = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getDescription() : null;
        if (SchemeMfInstrumentClassifier.looksLikeListedEtfTicker(symbol)
                || SchemeMfInstrumentClassifier.nameSuggestsEtf(name)
                || !SchemeMfInstrumentClassifier.isSchemeMfIsin(isin)) {
            return;
        }
        String isinKey = isin.trim().toUpperCase(Locale.ROOT);
        // Always re-apply human Symbol/Company for scheme MF (fixes INF* / REC poison).
        applySchemeMfDisplayIdentity(trade, isinKey);
        if (symbol == null || !symbol.equals(trade.getSymbol())) {
            log.info("Healed scheme MF display for ISIN {} (was symbol={})", isinKey, symbol);
        }
    }

    private void applySchemeMfKeepIsin(TradeDetails trade) {
        String isinKey = SchemeMfInstrumentClassifier.schemeMfIsinKey(
                trade.getSymbol(),
                trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getIsin() : null);
        if (isinKey == null) {
            isinKey = extractIsinKey(trade);
        }
        if (isinKey == null) {
            return;
        }
        applySchemeMfDisplayIdentity(trade, isinKey);
    }

    /**
     * Book identity = {@code instrumentInfo.isin}; UI Symbol/Company = human fund name.
     * Never put bare INF* into Symbol when a broker/parser name exists.
     */
    private void applySchemeMfDisplayIdentity(TradeDetails trade, String isinKey) {
        InstrumentInfo ii = ensureInstrumentInfo(trade);
        ii.setIsin(isinKey);
        String existingDesc = ii.getDescription();
        String brokerDesc = SchemeMfInstrumentClassifier.usableSchemeMfBrokerDescription(
                existingDesc, isinKey);
        String displayName = SchemeMfDisplayNames.resolveDisplayName(null, brokerDesc, isinKey);
        String displaySymbol = SchemeMfDisplayNames.resolveDisplaySymbol(null, brokerDesc, isinKey);
        boolean descNeedsClean = existingDesc == null || existingDesc.isBlank()
                || brokerDesc == null
                || existingDesc.contains("#")
                || SchemeMfInstrumentClassifier.isSchemeMfIsin(existingDesc);
        if (displayName != null && descNeedsClean) {
            ii.setDescription(displayName);
        }
        String existingSymbol = trade.getSymbol();
        boolean symbolNeedsClean = existingSymbol == null || existingSymbol.isBlank()
                || SchemeMfInstrumentClassifier.isSchemeMfIsin(existingSymbol)
                || SchemeMfInstrumentClassifier.isUnsafeNameToTickerMap(existingDesc, existingSymbol)
                || existingSymbol.contains("#")
                || existingSymbol.toUpperCase(Locale.ROOT).contains("MF-");
        if (displaySymbol != null && symbolNeedsClean) {
            trade.setSymbol(displaySymbol);
            ii.setSymbol(displaySymbol);
        } else if (existingSymbol != null && !existingSymbol.isBlank()
                && (ii.getSymbol() == null || ii.getSymbol().isBlank())) {
            ii.setSymbol(existingSymbol);
        }
    }

    private boolean isSchemeMfTrade(TradeDetails trade) {
        if (trade == null) {
            return false;
        }
        String symbol = trade.getSymbol();
        String isin = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getIsin() : null;
        String name = trade.getInstrumentInfo() != null ? trade.getInstrumentInfo().getDescription() : null;
        return SchemeMfInstrumentClassifier.mustKeepIsinBookKey(symbol, isin, name);
    }

    private void applySymbolNameFallback(List<TradeDetails> trades, Set<TradeDetails> skipTrades) {
        List<String> queries = new java.util.ArrayList<>();
        for (TradeDetails trade : trades) {
            if (skipTrades.contains(trade) || isSchemeMfTrade(trade)) {
                continue;
            }
            String sym = trade.getSymbol();
            if (sym != null && !sym.isBlank() && !validationUtils.isValidIsin(sym.trim())) {
                queries.add(stripBrokerSeriesSuffix(sym.trim().toUpperCase(Locale.ROOT)));
            }
            InstrumentInfo info = trade.getInstrumentInfo();
            if (info != null && info.getDescription() != null && !info.getDescription().isBlank()) {
                String desc = stripBrokerSeriesSuffix(info.getDescription().trim());
                if (!desc.isBlank()) {
                    queries.add(desc);
                }
            }
        }
        queries = queries.stream().distinct().collect(Collectors.toList());
        if (queries.isEmpty()) {
            return;
        }
        try {
            Map<String, Map<String, String>> byQuery = marketDataApiClient.resolveTickersByQueries(
                    queries, java.util.Arrays.asList("SYMBOL", "COMPANY_NAME"));
            if (byQuery == null || byQuery.isEmpty()) {
                return;
            }
            for (TradeDetails trade : trades) {
                if (skipTrades.contains(trade) || isSchemeMfTrade(trade)) {
                    continue;
                }
                String sym = trade.getSymbol();
                String originalSym = sym != null ? stripBrokerSeriesSuffix(sym.trim().toUpperCase(Locale.ROOT)) : null;

                Map<String, String> symbolHit = originalSym != null ? byQuery.get(originalSym) : null;
                Map<String, String> nameHit = null;
                if (trade.getInstrumentInfo() != null
                        && trade.getInstrumentInfo().getDescription() != null) {
                    String desc = stripBrokerSeriesSuffix(trade.getInstrumentInfo().getDescription().trim());
                    nameHit = byQuery.get(desc.toUpperCase(Locale.ROOT));
                    if (nameHit == null) {
                        nameHit = byQuery.get(desc);
                    }
                }

                Map<String, String> hit = pickBestQueryHit(symbolHit, nameHit, originalSym);
                if (hit == null) {
                    continue;
                }
                String ticker = hit.get("symbol");
                String description = hit.get("description");
                if (ticker != null && !ticker.isBlank() && !validationUtils.isValidIsin(ticker)) {
                    String cleanTicker = ticker.trim().toUpperCase(Locale.ROOT);
                    if (SchemeMfInstrumentClassifier.isUnsafeNameToTickerMap(description, cleanTicker)
                            || SchemeMfInstrumentClassifier.isUnsafeNameToTickerMap(
                                    trade.getInstrumentInfo() != null
                                            ? trade.getInstrumentInfo().getDescription() : null,
                                    cleanTicker)) {
                        continue;
                    }
                    if (originalSym == null || !cleanTicker.equals(originalSym)) {
                        trade.setSymbol(cleanTicker);
                        ensureInstrumentInfo(trade).setSymbol(cleanTicker);
                    }
                }
                if (description != null && !description.isBlank()) {
                    ensureInstrumentInfo(trade).setDescription(description.trim());
                }
            }
        } catch (Exception ex) {
            log.warn("SYMBOL/NAME fallback resolve failed: {}", ex.getMessage());
        }
    }

    /**
     * Prefer a SYMBOL hit that actually changes the ticker; otherwise use NAME
     * (e.g. IDEA→IDEA no-op should not block IDEA→VODAFONEIDEA via company name).
     */
    private Map<String, String> pickBestQueryHit(
            Map<String, String> symbolHit, Map<String, String> nameHit, String originalSym) {
        if (symbolHit != null) {
            String ticker = symbolHit.get("symbol");
            if (ticker != null && !ticker.isBlank() && !validationUtils.isValidIsin(ticker)) {
                String clean = ticker.trim().toUpperCase(Locale.ROOT);
                if (originalSym == null || !clean.equals(originalSym)) {
                    return symbolHit;
                }
            }
        }
        if (nameHit != null) {
            return nameHit;
        }
        return symbolHit;
    }

    /** Strip broker series suffixes ({@code -EQ}, {@code -BE}) before NAME/SYMBOL search. */
    static String stripBrokerSeriesSuffix(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        return value.replaceAll("(?i)\\s*-\\s*(EQ|BE)\\s*$", "").trim();
    }

    /** @return true when ISIN lookup produced a non-ISIN ticker (do not overwrite with NAME/SYMBOL). */
    private boolean applyResolved(TradeDetails trade, Map<String, Map<String, String>> resolved) {
        String isinKey = extractIsinKey(trade);
        String currentSymbol = trade.getSymbol();
        boolean symbolIsIsin = currentSymbol != null && validationUtils.isValidIsin(currentSymbol.trim());

        if (isinKey != null && resolved.containsKey(isinKey)) {
            // Never apply equity ticker to scheme MF ISINs (defense in depth), while allowing listed ETFs.
            if (isSchemeMfTrade(trade)) {
                applySchemeMfKeepIsin(trade);
                return true;
            }

            Map<String, String> info = resolved.get(isinKey);
            String ticker = info.get("symbol");
            String description = info.get("description");
            boolean tickerResolved = false;

            if (ticker != null && !ticker.isBlank() && !validationUtils.isValidIsin(ticker.trim())) {
                String cleanTicker = ticker.trim().toUpperCase(Locale.ROOT);
                if (SchemeMfInstrumentClassifier.isUnsafeNameToTickerMap(description, cleanTicker)) {
                    log.warn("Skipping unsafe ISIN→ticker map {} → {} (tradeId={})",
                            isinKey, cleanTicker, trade.getTradeId());
                } else {
                    trade.setSymbol(cleanTicker);
                    ensureInstrumentInfo(trade).setSymbol(cleanTicker);
                    tickerResolved = true;
                }
            } else if (symbolIsIsin) {
                log.warn("Portfolio sync: could not resolve ticker for ISIN {} (tradeId={})",
                        isinKey, trade.getTradeId());
            }

            if (description != null && !description.isBlank()) {
                ensureInstrumentInfo(trade).setDescription(description.trim());
            }

            InstrumentInfo ii = ensureInstrumentInfo(trade);
            if (ii.getIsin() == null || ii.getIsin().isBlank()) {
                ii.setIsin(isinKey);
            }
            return tickerResolved;
        }

        if (symbolIsIsin) {
            log.warn("Portfolio sync: no market-data match for ISIN {} (tradeId={}) — emitting as-is",
                    currentSymbol, trade.getTradeId());
        }
        return false;
    }

    private String extractIsinKey(TradeDetails trade) {
        if (trade == null) {
            return null;
        }
        InstrumentInfo info = trade.getInstrumentInfo();
        if (info != null && info.getIsin() != null && !info.getIsin().isBlank()) {
            return info.getIsin().trim().toUpperCase();
        }
        String sym = trade.getSymbol();
        if (sym != null && validationUtils.isValidIsin(sym.trim())) {
            return sym.trim().toUpperCase();
        }
        return null;
    }

    private InstrumentInfo ensureInstrumentInfo(TradeDetails trade) {
        if (trade.getInstrumentInfo() == null) {
            trade.setInstrumentInfo(new InstrumentInfo());
        }
        return trade.getInstrumentInfo();
    }
}
