package am.trade.common.util;

import am.trade.common.models.PortfolioMetrics;
import am.trade.common.models.PortfolioModel;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * Mirrors portfolio AccountsHub {@code isCdslAggregator}: residual/clear CDSL CAS books
 * that should not appear as empty Trade portfolio cards when they have no holdings.
 */
public final class CdslAggregatorBooks {

    private CdslAggregatorBooks() {
    }

    /**
     * True when name/broker look like the CDSL residual aggregator (not a named DP book).
     */
    public static boolean looksLikeCdslAggregator(String name, String brokerType) {
        if (brokerType != null && "CDSL".equalsIgnoreCase(brokerType.trim())) {
            return true;
        }
        if (name == null || name.isBlank()) {
            return false;
        }
        String n = name.trim().toLowerCase(Locale.ROOT);
        return n.contains("cdsl")
                || n.equals("cas")
                || n.contains("cas aggregator")
                || n.contains("cas mutual")
                || n.equals("cdsl cas");
    }

    /** Empty Trade shell: no linked trades and no positive totalValue. */
    public static boolean isEmptyTradeShell(PortfolioModel portfolio) {
        if (portfolio == null) {
            return true;
        }
        if (portfolio.getTradeIds() != null && !portfolio.getTradeIds().isEmpty()) {
            return false;
        }
        PortfolioMetrics metrics = portfolio.getMetrics();
        if (metrics == null || metrics.getTotalValue() == null) {
            return true;
        }
        return metrics.getTotalValue().compareTo(BigDecimal.ZERO) <= 0;
    }
}
