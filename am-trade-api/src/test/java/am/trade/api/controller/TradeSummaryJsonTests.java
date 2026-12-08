package am.trade.api.controller;

import am.trade.api.service.TradeSummaryService;
import am.trade.common.config.JacksonConfig;
import am.trade.common.models.TradeSummary;
import am.trade.dashboard.service.MetricsCalculationService;
import am.trade.dashboard.service.TradeMetricsCalculationService;
import am.trade.exceptions.handler.GlobalExceptionHandler;
import am.trade.models.enums.AssetClass;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = TradeSummaryController.class)
@ContextConfiguration(classes = {
        TradeSummaryController.class, JacksonConfig.class, GlobalExceptionHandler.class
})
@AutoConfigureMockMvc(addFilters = false)
class TradeSummaryJsonTests {
    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private TradeSummaryService tradeSummaryService;

    @MockitoBean
    private TradeMetricsCalculationService tradeMetricsCalculationService;

    @MockitoBean
    private MetricsCalculationService metricsCalculationService;

    @Test
    void acceptsJsonWithAssetClassDistribution() throws Exception {
        when(tradeSummaryService.saveTradeSummary(any())).thenAnswer(invocation -> {
            TradeSummary summary = invocation.getArgument(0);
            assertEquals(2, summary.getDistributionMetrics().getTradeCountByAssetClass().get(AssetClass.STOCK));
            summary.setId("fixture-summary");
            return summary;
        });
        mvc.perform(post("/v1/trade-summary")
                        .contentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8))
                        .content("""
                                {
                                  "name": "Synthetic summary",
                                  "distributionMetrics": {"tradeCountByAssetClass": {"STOCK": 2}}
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("fixture-summary"))
                .andExpect(jsonPath("$.distributionMetrics.tradeCountByAssetClass.STOCK").value(2));
    }

    @Test
    void reportsUnsupportedRequestContentTypeAs415() throws Exception {
        mvc.perform(post("/v1/trade-summary").contentType(MediaType.TEXT_PLAIN).content("invalid"))
                .andExpect(status().isUnsupportedMediaType());
    }
}
