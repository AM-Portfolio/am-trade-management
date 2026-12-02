package am.trade.api.client;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AmPortfolioDemoClientTest {

    private RestTemplate restTemplate;
    private MockRestServiceServer server;
    private AmPortfolioDemoClient client;

    @BeforeEach
    void setUp() {
        restTemplate = new RestTemplate();
        server = MockRestServiceServer.createServer(restTemplate);
        client = new AmPortfolioDemoClient(restTemplate, "http://am-portfolio:8080", "test-internal-secret");
    }

    @AfterEach
    void tearDown() {
        server.verify();
    }

    @Test
    void ensurePersonalDemoId_returnsPortfolioId() {
        server.expect(requestTo("http://am-portfolio:8080/v1/portfolios/internal/demo?ownerId=owner-1"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Internal-Secret", "test-internal-secret"))
                .andRespond(withSuccess("{\"portfolioId\":\"personal-demo-1\"}", MediaType.APPLICATION_JSON));

        assertEquals("personal-demo-1", client.ensurePersonalDemoId("owner-1"));
    }

    @Test
    void ensurePersonalDemoId_204_returnsNull() {
        server.expect(requestTo("http://am-portfolio:8080/v1/portfolios/internal/demo?ownerId=owner-1"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        assertNull(client.ensurePersonalDemoId("owner-1"));
    }

    @Test
    void ensurePersonalDemoId_blankSecret_returnsNull() {
        AmPortfolioDemoClient noSecret = new AmPortfolioDemoClient(
                restTemplate, "http://am-portfolio:8080", "");
        assertNull(noSecret.ensurePersonalDemoId("owner-1"));
    }

    @Test
    void ensurePersonalDemoId_blankBaseUrl_returnsNull() {
        AmPortfolioDemoClient noUrl = new AmPortfolioDemoClient(
                restTemplate, "", "test-internal-secret");
        assertNull(noUrl.ensurePersonalDemoId("owner-1"));
    }
}
