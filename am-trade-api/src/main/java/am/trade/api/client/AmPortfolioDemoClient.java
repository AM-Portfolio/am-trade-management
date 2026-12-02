package am.trade.api.client;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Duration;

/**
 * Resolves the owner's personal DEMO portfolio id from am-portfolio so trade inject
 * never publishes the shared {@code app.demo.portfolio-id} template as a list identity.
 */
@Slf4j
@Component
public class AmPortfolioDemoClient {

    private final RestTemplate restTemplate;
    private final String baseUrl;
    private final String internalSecret;

    @Autowired
    public AmPortfolioDemoClient(
            RestTemplateBuilder restTemplateBuilder,
            // Base URL from Vault AM_PORTFOLIO_SERVICE_URL — no hardcoded ClusterIP default.
            @Value("${am.portfolio.service.url:}") String baseUrl,
            @Value("${app.jwt.internal-secret:}") String internalSecret) {
        this(restTemplateBuilder
                        .setConnectTimeout(Duration.ofSeconds(3))
                        .setReadTimeout(Duration.ofSeconds(15))
                        .build(),
                baseUrl,
                internalSecret);
    }

    /** Test / custom RestTemplate entry point. */
    AmPortfolioDemoClient(RestTemplate restTemplate, String baseUrl, String internalSecret) {
        this.baseUrl = baseUrl != null && baseUrl.endsWith("/")
                ? baseUrl.substring(0, baseUrl.length() - 1)
                : (baseUrl != null ? baseUrl : "");
        this.internalSecret = internalSecret != null ? internalSecret : "";
        this.restTemplate = restTemplate;
    }

    /**
     * @return personal DEMO portfolio id, or null when ineligible / unconfigured / unreachable
     */
    public String ensurePersonalDemoId(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return null;
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            log.warn("am.portfolio.service.url unset - cannot ensure personal DEMO on am-portfolio");
            return null;
        }
        if (internalSecret.isBlank()) {
            log.warn("app.jwt.internal-secret is unset - cannot ensure personal DEMO on am-portfolio");
            return null;
        }

        String url = UriComponentsBuilder
                .fromUriString(baseUrl + "/v1/portfolios/internal/demo")
                .queryParam("ownerId", ownerId)
                .toUriString();

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Secret", internalSecret);

        try {
            ResponseEntity<JsonNode> response = restTemplate.exchange(
                    url, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
            if (response.getStatusCode().value() == 204 || response.getBody() == null) {
                return null;
            }
            JsonNode body = response.getBody();
            JsonNode idNode = body.get("portfolioId");
            if (idNode == null || idNode.isNull()) {
                return null;
            }
            String id = idNode.asText();
            return id != null && !id.isBlank() ? id.trim() : null;
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode().value() == 204) {
                return null;
            }
            log.warn("am-portfolio internal demo ensure failed ownerId={} status={} body={}",
                    ownerId, e.getStatusCode().value(), e.getResponseBodyAsString());
            return null;
        } catch (RestClientException e) {
            log.warn("am-portfolio internal demo ensure transport error ownerId={}: {}",
                    ownerId, e.getMessage());
            return null;
        }
    }
}
