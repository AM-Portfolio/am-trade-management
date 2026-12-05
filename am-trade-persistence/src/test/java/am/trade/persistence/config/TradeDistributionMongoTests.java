package am.trade.persistence.config;

import am.trade.common.models.TradeDistributionMetrics;
import am.trade.common.models.TradeSummaryDetailed;
import am.trade.models.enums.AssetClass;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.convert.NoOpDbRefResolver;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TradeDistributionMongoTests {
    private MappingMongoConverter converter;

    @BeforeEach
    void setUp() {
        var conversions = new MongoDateTimeConfig().mongoCustomConversions();
        var mappingContext = new MongoMappingContext();
        mappingContext.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        mappingContext.afterPropertiesSet();
        converter = new MappingMongoConverter(NoOpDbRefResolver.INSTANCE, mappingContext);
        converter.setCustomConversions(conversions);
        converter.afterPropertiesSet();
    }

    @Test
    void storesAndReadsAllAssetClassMapsInDetailedSummary() {
        var customAsset = AssetClass.fromCode("CUSTOM_ASSET", null);
        var metrics = TradeDistributionMetrics.builder()
                .tradeCountByAssetClass(Map.of(AssetClass.STOCK, 2, customAsset, 1))
                .profitByAssetClass(Map.of(customAsset, new BigDecimal("125.75")))
                .winRateByAssetClass(Map.of(AssetClass.STOCK, new BigDecimal("0.50")))
                .build();
        var summary = TradeSummaryDetailed.builder().distributionMetrics(metrics).build();

        var stored = new Document();
        converter.write(summary, stored);

        var storedMetrics = stored.get("distributionMetrics", Document.class);
        assertThat(storedMetrics.get("tradeCountByAssetClass", Document.class))
                .containsEntry("STOCK", 2)
                .containsEntry("CUSTOM_ASSET", 1);
        assertThat(converter.read(TradeSummaryDetailed.class, stored).getDistributionMetrics()).isEqualTo(metrics);
    }

    @Test
    void readsNumericStringsAndDecimalsInExistingDocuments() {
        var stored = new Document("distributionMetrics",
                new Document("profitByAssetClass", new Document("STOCK", "125.75"))
                        .append("winRateByAssetClass", new Document("ETF", new Decimal128(new BigDecimal("0.75")))));

        var metrics = converter.read(TradeSummaryDetailed.class, stored).getDistributionMetrics();

        assertThat(metrics.getProfitByAssetClass()).containsEntry(AssetClass.STOCK, new BigDecimal("125.75"));
        assertThat(metrics.getWinRateByAssetClass()).containsEntry(AssetClass.ETF, new BigDecimal("0.75"));
        assertThat(metrics.getTradeCountByAssetClass()).isNull();
    }
}
