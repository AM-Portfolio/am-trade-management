package am.trade.api.controller;

import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import am.trade.api.service.TradeApiService;
import am.trade.api.service.TradeManagementService;
import am.trade.api.service.TradeValuation;
import am.trade.common.models.TradeDetails;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@RestController
@RequestMapping("/v2/trades")
@Tag(name = "Trade API v2", description = "Version 2 API for trade operations (Paginated)")
@RequiredArgsConstructor
@Slf4j
@Validated
public class TradeControllerV2 {

    private final TradeApiService tradeApiService;
    private final TradeManagementService tradeManagementService;

    public record ValuationRequest(@NotEmpty @Size(max = 250) List<@NotBlank String> tradeIds) {}

    @PostMapping("/valuations")
    @Operation(summary = "Get current valuations for the authenticated user's open trades")
    public List<TradeValuation> getOpenTradeValuations(@Valid @RequestBody ValuationRequest request) {
        return tradeManagementService.getOpenTradeValuations(request.tradeIds());
    }

    @Operation(summary = "Get paginated trade details by portfolio ID and symbols")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Trade details found"),
            @ApiResponse(responseCode = "400", description = "Invalid request parameters"),
            @ApiResponse(responseCode = "500", description = "Internal server error")
    })
    @GetMapping("/details/portfolio/{portfolioId}")
    public ResponseEntity<Page<TradeDetails>> getTradeDetailsByPortfolioAndSymbolsPage(
            @Parameter(description = "Portfolio ID") @PathVariable String portfolioId,
            @Parameter(description = "Symbols to filter by (optional)") @RequestParam(required = false) List<String> symbols,
            @RequestParam(defaultValue = "true") boolean includeLivePrices,
            Pageable pageable) {

        log.info("Fetching v2 paginated trade details for portfolio: {} with symbols: {}", portfolioId, symbols);
        Page<TradeDetails> tradeDetails = tradeApiService.getTradeDetailsByPortfolioAndSymbolsPage(
                portfolioId, symbols, pageable, includeLivePrices);
        return ResponseEntity.ok(tradeDetails);
    }
}
