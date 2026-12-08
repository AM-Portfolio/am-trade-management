package am.trade.api.config;

import am.trade.api.controller.PortfolioSummaryController;
import am.trade.api.controller.TradeManagementController;
import am.trade.api.controller.TradeControllerV2;
import am.trade.api.client.AmPortfolioDemoClient;
import am.trade.api.service.TradeApiService;
import am.trade.api.service.TradeManagementService;
import am.trade.api.service.TradeValuation;
import am.trade.api.service.impl.PortfolioSummaryServiceImpl;
import am.trade.common.models.CalendarLatestActivity;
import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.PortfolioModel;
import am.trade.common.models.TradeDetails;
import am.trade.exceptions.handler.GlobalExceptionHandler;
import am.trade.services.service.PortfolioService;
import am.trade.services.service.TradeDetailsService;
import org.junit.jupiter.api.Test;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {PortfolioSummaryController.class, TradeManagementController.class, TradeControllerV2.class},
        properties = "springdoc.api-docs.path=/api-docs")
@ContextConfiguration(classes = {
        PortfolioSummaryController.class, PortfolioSummaryServiceImpl.class,
        TradeManagementController.class, TradeControllerV2.class, GlobalExceptionHandler.class
})
@ImportAutoConfiguration({
        SpringDocConfiguration.class, SpringDocConfigProperties.class, SpringDocWebMvcConfiguration.class
})
@AutoConfigureMockMvc(addFilters = false)
class TradeOpenApiTests {
    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private PortfolioService portfolioService;

    @MockitoBean
    private TradeDetailsService tradeDetailsService;

    @MockitoBean
    private AmPortfolioDemoClient amPortfolioDemoClient;

    @MockitoBean
    private TradeApiService tradeApiService;

    @MockitoBean
    private TradeManagementService tradeManagementService;

    @Test
    void generatesOpenApiWithTradeExceptionAdviceEnabled() throws Exception {
        mvc.perform(get("/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").isString())
                .andExpect(jsonPath("$.paths['/v1/portfolio-summary/{portfolioId}/performance'].get").exists())
                .andExpect(jsonPath("$.paths['/v1/trades/calendar/latest-activity'].get").exists())
                .andExpect(jsonPath("$.paths['/v2/trades/valuations'].post").exists());
    }

    @Test
    void openTradeValuationsReturnsCompactMarksAndRejectsEmptyBatches() throws Exception {
        when(tradeManagementService.getOpenTradeValuations(List.of("fixture"))).thenReturn(List.of(
                new TradeValuation("fixture", new BigDecimal("110"), new BigDecimal("200"),
                        null, new BigDecimal("100"), null, "COST",
                        java.time.Instant.parse("2026-12-08T05:30:00Z"), true)));

        mvc.perform(post("/v2/trades/valuations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tradeIds\":[\"fixture\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].tradeId").value("fixture"))
                .andExpect(jsonPath("$[0].currentPrice").value(110))
                .andExpect(jsonPath("$[0].profitLoss").value(200))
                .andExpect(jsonPath("$[0].todayProfitLoss").value(100))
                .andExpect(jsonPath("$[0].quoteTimestamp").value("2026-12-08T05:30:00Z"))
                .andExpect(jsonPath("$[0].priceStale").value(true));

        mvc.perform(post("/v2/trades/valuations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tradeIds\":[]}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void calendarLatestActivityReturnsTheUiContract() throws Exception {
        when(tradeManagementService.getLatestCalendarActivity("fixture")).thenReturn(Optional.of(
                new CalendarLatestActivity(LocalDate.of(2026, 12, 3), 2026, 12)));
        when(tradeManagementService.getLatestCalendarActivity("empty")).thenReturn(Optional.empty());

        mvc.perform(get("/v1/trades/calendar/latest-activity").param("portfolioId", "fixture"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastTradeDate").value("2026-12-03"))
                .andExpect(jsonPath("$.year").value(2026))
                .andExpect(jsonPath("$.month").value(12));
        mvc.perform(get("/v1/trades/calendar/latest-activity").param("portfolioId", "empty"))
                .andExpect(status().isNoContent());
    }

    @Test
    void portfolioPerformanceReturnsSeriesForOpenTradeWithoutMetrics() throws Exception {
        List<String> tradeIds = List.of("open-trade");
        when(portfolioService.findByPortfolioId("fixture")).thenReturn(Optional.of(
                PortfolioModel.builder().portfolioId("fixture").tradeIds(tradeIds).build()));
        when(tradeDetailsService.findModelsByTradeIds(tradeIds)).thenReturn(List.of(
                TradeDetails.builder().entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 12, 3, 10, 0))
                        .build()).build()));

        mvc.perform(get("/v1/portfolio-summary/fixture/performance")
                        .param("startDate", "2026-12-03")
                        .param("endDate", "2026-12-04"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$['2026-12-03']").value(0.0))
                .andExpect(jsonPath("$['2026-12-04']").value(0.0));
    }
}
