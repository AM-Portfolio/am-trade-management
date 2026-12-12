package am.trade.api.controller;

import am.trade.api.service.PortfolioApiService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PortfolioDeleteIdTest {

    @Test
    void queryDeletePreservesSpacesPlusAndPercentInLegacyId() throws Exception {
        PortfolioApiService service = mock(PortfolioApiService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new PortfolioController(service)).build();

        mvc.perform(delete("/v1/portfolios")
                        .queryParam("portfolioId", "2 sources + 100%")
                        .queryParam("deleteTrades", "true"))
                .andExpect(status().isNoContent());

        verify(service).deletePortfolio("2 sources + 100%", true);
    }
}
