package am.trade.common.util;

import java.util.Locale;

/**
 * Scheme mutual-fund vs listed-ETF / equity rules for Trade holdings.
 * Mirrors portfolio {@code HoldingInstrumentClassifier} keep-ISIN / quarantine rules
 * without a hard dependency on portfolio-model.
 */
public final class SchemeMfInstrumentClassifier {

    private SchemeMfInstrumentClassifier() {
    }

    /**
     * Scheme MF ISIN ({@code INF*}) that is not a listed ETF cash ticker.
     * These must keep ISIN as the book key and never resolve to equity LTP tickers.
     */
    public static boolean isSchemeMfIsin(String isinOrSymbol) {
        if (isinOrSymbol == null || isinOrSymbol.isBlank()) {
            return false;
        }
        String u = isinOrSymbol.trim().toUpperCase(Locale.ROOT);
        if (u.length() != 12 || !u.startsWith("INF")) {
            return false;
        }
        return !looksLikeListedEtfTicker(u);
    }

    /**
     * True when this row must keep ISIN as storage/book key — never an equity cash ticker.
     * Listed ETF demat (NIFTYBEES / name contains ETF|BEES) may still resolve via market-data.
     */
    public static boolean mustKeepIsinBookKey(String symbol, String isin, String name) {
        if (looksLikeListedEtfTicker(symbol) || nameSuggestsEtf(name)) {
            return false;
        }
        if (isUnsafeNameToTickerMap(name, symbol)) {
            return true;
        }
        return isSchemeMfIsin(isin) || isSchemeMfIsin(symbol);
    }

    /**
     * Scheme MF (and unsafe AMC→equity maps) must never take equity cash LTP.
     */
    public static boolean quarantineEquityLtp(String symbol, String isin, String name) {
        if (isUnsafeNameToTickerMap(name, symbol)) {
            return true;
        }
        if (looksLikeListedEtfTicker(symbol) || nameSuggestsEtf(name)) {
            return false;
        }
        return isSchemeMfIsin(isin) || isSchemeMfIsin(symbol);
    }

    public static boolean looksLikeListedEtfTicker(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return false;
        }
        String u = symbol.trim().toUpperCase(Locale.ROOT);
        return u.endsWith("BEES")
                || u.contains("ETF")
                || u.endsWith("IETF")
                || (u.endsWith("GOLD") && u.length() <= 12);
    }

    public static boolean nameSuggestsEtf(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String u = name.toUpperCase(Locale.ROOT);
        return u.contains("ETF") || u.contains("BEES");
    }

    /**
     * Reject dangerous name→ticker maps (Bandhan AMC / MF scheme must never become RECLTD).
     */
    public static boolean isUnsafeNameToTickerMap(String holdingName, String ticker) {
        if (holdingName == null || ticker == null) {
            return false;
        }
        String name = holdingName.toUpperCase(Locale.ROOT);
        String t = ticker.trim().toUpperCase(Locale.ROOT);
        if (t.isBlank() || looksLikeListedEtfTicker(t)) {
            return false;
        }
        if ("RECLTD".equals(t) && !(name.contains("REC LTD")
                || name.contains("REC LIMITED")
                || name.contains("RURAL ELECTRIFICATION")
                || name.matches(".*\\bREC\\b.*"))) {
            return true;
        }
        // Bond-style tickers (829REC34) poisoning MF rows.
        if (t.matches("\\d{3,}[A-Z].*") && nameLooksLikeAmcOrMfScheme(name)) {
            return true;
        }
        if (nameLooksLikeAmcOrMfScheme(name) && !nameMentionsTicker(name, t)) {
            return true;
        }
        return false;
    }

    static boolean nameLooksLikeAmcOrMfScheme(String nameUpper) {
        if (nameUpper == null || nameUpper.isBlank()) {
            return false;
        }
        if (nameUpper.contains("ETF") || nameUpper.contains("BEES")) {
            return false;
        }
        if (nameUpper.contains("BANDHAN")
                || nameUpper.contains("MUTUAL FUND")
                || nameUpper.contains("MUTUALFUND")
                || nameUpper.contains("GROWTH PLAN")
                || nameUpper.contains("DIRECT PLAN")
                || nameUpper.contains("DIRECT-GROWTH")
                || nameUpper.contains("DIRECT GROWTH")
                || nameUpper.contains("AMC LTD")
                || nameUpper.contains("AMC ")) {
            return true;
        }
        return nameUpper.contains(" MF-") || (nameUpper.contains("#") && nameUpper.contains(" MF"));
    }

    static boolean nameMentionsTicker(String nameUpper, String tickerUpper) {
        if (nameUpper == null || tickerUpper == null || tickerUpper.length() < 3) {
            return false;
        }
        String compact = nameUpper.replaceAll("[^A-Z0-9]", "");
        return compact.contains(tickerUpper) || nameUpper.contains(tickerUpper);
    }

    /** Prefer instrument ISIN when present; else ISIN-shaped symbol. */
    public static String schemeMfIsinKey(String symbol, String isin) {
        if (isSchemeMfIsin(isin)) {
            return isin.trim().toUpperCase(Locale.ROOT);
        }
        if (isSchemeMfIsin(symbol)) {
            return symbol.trim().toUpperCase(Locale.ROOT);
        }
        return null;
    }

    /**
     * Equity/bond issuer labels that market-data left on scheme-MF rows after poison
     * (e.g. {@code REC LIMITED} on an {@code INF*} book). Not usable as fund display names.
     */
    public static boolean looksLikeMdPoisonedIssuerDescription(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String u = name.trim().toUpperCase(Locale.ROOT);
        if (nameLooksLikeAmcOrMfScheme(u) || nameSuggestsEtf(name)) {
            return false;
        }
        return "REC LIMITED".equals(u)
                || "REC LTD".equals(u)
                || "RECLTD".equals(u)
                || u.startsWith("REC LIMITED");
    }

    /**
     * Broker description safe to use for scheme-MF display / catalog search.
     * Drops MD-poisoned issuer strings on {@code INF*} rows.
     */
    public static String usableSchemeMfBrokerDescription(String name, String isin) {
        if (name == null || name.isBlank()) {
            return null;
        }
        if (isSchemeMfIsin(isin) && looksLikeMdPoisonedIssuerDescription(name)) {
            return null;
        }
        return name;
    }
}
