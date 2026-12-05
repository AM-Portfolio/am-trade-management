package am.trade.api.service.impl;

import am.trade.api.dto.DashboardPreferencesRequest;
import am.trade.api.dto.DashboardPreferencesResponse;
import am.trade.api.service.UserPreferencesService;
import am.trade.common.models.DashboardPreferences;
import am.trade.persistence.repository.DashboardPreferencesRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Implementation of UserPreferencesService for managing user dashboard preferences
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class UserPreferencesServiceImpl implements UserPreferencesService {

    private static final int USER_LOCK_STRIPES = 64;

    private final DashboardPreferencesRepository dashboardPreferencesRepository;
    private final MongoTemplate mongoTemplate;
    private final Object[] userLocks = createUserLocks();

    private static Object[] createUserLocks() {
        Object[] locks = new Object[USER_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private Object lockFor(String userId) {
        String key = Objects.requireNonNullElse(userId, "");
        return userLocks[(key.hashCode() & 0x7fffffff) % userLocks.length];
    }

    private Optional<DashboardPreferences> findLatest(String userId) {
        List<DashboardPreferences> matches = dashboardPreferencesRepository.findAllByUserIdOrderByUpdatedAtDesc(userId);
        if (matches == null || matches.isEmpty()) {
            return Optional.empty();
        }
        return matches.stream().filter(Objects::nonNull)
                .max(java.util.Comparator.comparing(DashboardPreferences::getUpdatedAt,
                        java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder()))
                        .thenComparing(DashboardPreferences::getId,
                                java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
    }

    @Override
    public DashboardPreferencesResponse getDashboardPreferences(String userId) {
        log.debug("Getting dashboard preferences for user: {}", userId);

        Optional<DashboardPreferences> preferencesOpt;
        synchronized (lockFor(userId)) {
            preferencesOpt = findLatest(userId);
        }

        if (preferencesOpt.isPresent()) {
            return convertToResponse(preferencesOpt.get());
        } else {
            log.info("No dashboard preferences found for user: {}, returning default preferences", userId);
            return createDefaultPreferences(userId);
        }
    }

    @Override
    public DashboardPreferencesResponse saveDashboardPreferences(String userId, DashboardPreferencesRequest request) {
        log.debug("Saving dashboard preferences for user: {}", userId);

        synchronized (lockFor(userId)) {
            Optional<DashboardPreferences> existingPrefs = findLatest(userId);
            DashboardPreferences savedPreferences;

            if (mongoTemplate != null) {
                savedPreferences = upsertPreferencesAtomically(userId, request, existingPrefs.isPresent());
            } else {
                DashboardPreferences preferences = existingPrefs.isPresent()
                        ? updateExistingPreferences(existingPrefs.get(), request)
                        : createNewPreferences(userId, request);
                savedPreferences = dashboardPreferencesRepository.save(preferences);
            }

            log.info("Dashboard preferences saved for user: {}", userId);
            return convertToResponse(savedPreferences);
        }
    }

    private DashboardPreferences upsertPreferencesAtomically(
            String userId, DashboardPreferencesRequest request, boolean alreadyExists) {
        LocalDateTime now = LocalDateTime.now();
        Query query = Query.query(Criteria.where("userId").is(userId));
        Update update = new Update()
                .setOnInsert("userId", userId)
                .setOnInsert("createdAt", now)
                .set("defaultMetricTypes", request.getDefaultMetricTypes())
                .set("favoritePortfolioIds", request.getFavoritePortfolioIds())
                .set("defaultTimeRange", request.getDefaultTimeRange())
                .set("customDaysRange", request.getCustomDaysRange())
                .set("showProfitLossChart", request.isShowProfitLossChart())
                .set("showWinRateChart", request.isShowWinRateChart())
                .set("showTradeFrequencyChart", request.isShowTradeFrequencyChart())
                .set("showInstrumentDistributionChart", request.isShowInstrumentDistributionChart())
                .set("additionalCharts", request.getAdditionalCharts())
                .set("updatedAt", now);

        if (!alreadyExists) {
            update.setOnInsert("_id", UUID.randomUUID().toString());
        }
        DashboardPreferences.WidgetLayout widgetLayout = toEntityWidgetLayout(request.getWidgetLayout());
        if (widgetLayout != null) {
            update.set("widgetLayout", widgetLayout);
        }

        FindAndModifyOptions options = FindAndModifyOptions.options().upsert(true).returnNew(true);
        try {
            return mongoTemplate.findAndModify(query, update, options, DashboardPreferences.class);
        } catch (DuplicateKeyException ex) {
            findLatest(userId);
            return mongoTemplate.findAndModify(query, update, options, DashboardPreferences.class);
        }
    }

    @Override
    public DashboardPreferencesResponse resetDashboardPreferences(String userId) {
        log.debug("Resetting dashboard preferences for user: {}", userId);

        synchronized (lockFor(userId)) {
            dashboardPreferencesRepository.deleteByUserId(userId);
        }
        log.info("Deleted existing dashboard preferences for user: {}", userId);

        // Return default preferences
        return createDefaultPreferences(userId);
    }

    /**
     * Convert a DashboardPreferences entity to a DashboardPreferencesResponse DTO
     */
    private DashboardPreferencesResponse convertToResponse(DashboardPreferences preferences) {
        DashboardPreferencesResponse.WidgetLayout widgetLayout = null;

        if (preferences.getWidgetLayout() != null && preferences.getWidgetLayout().getWidgets() != null) {
            List<DashboardPreferencesResponse.WidgetLayout.Widget> widgets = new ArrayList<>();

            for (DashboardPreferences.WidgetLayout.Widget widget : preferences.getWidgetLayout().getWidgets()) {
                widgets.add(DashboardPreferencesResponse.WidgetLayout.Widget.builder()
                        .id(widget.getId())
                        .type(widget.getType())
                        .row(widget.getRow())
                        .col(widget.getCol())
                        .sizeX(widget.getSizeX())
                        .sizeY(widget.getSizeY())
                        .config(widget.getConfig())
                        .build());
            }

            widgetLayout = DashboardPreferencesResponse.WidgetLayout.builder()
                    .widgets(widgets)
                    .build();
        }

        return DashboardPreferencesResponse.builder()
                .id(preferences.getId())
                .userId(preferences.getUserId())
                .defaultMetricTypes(preferences.getDefaultMetricTypes())
                .favoritePortfolioIds(preferences.getFavoritePortfolioIds())
                .defaultTimeRange(preferences.getDefaultTimeRange())
                .customDaysRange(preferences.getCustomDaysRange())
                .showProfitLossChart(preferences.isShowProfitLossChart())
                .showWinRateChart(preferences.isShowWinRateChart())
                .showTradeFrequencyChart(preferences.isShowTradeFrequencyChart())
                .showInstrumentDistributionChart(preferences.isShowInstrumentDistributionChart())
                .widgetLayout(widgetLayout)
                .additionalCharts(preferences.getAdditionalCharts())
                .createdAt(preferences.getCreatedAt())
                .updatedAt(preferences.getUpdatedAt())
                .build();
    }

    /**
     * Create default dashboard preferences for a user
     */
    private DashboardPreferencesResponse createDefaultPreferences(String userId) {
        LocalDateTime now = LocalDateTime.now();

        return DashboardPreferencesResponse.builder()
                .id(UUID.randomUUID().toString())
                .userId(userId)
                .defaultMetricTypes(Arrays.asList("PROFIT_LOSS", "WIN_RATE", "TRADE_COUNT"))
                .defaultTimeRange("MONTHLY")
                .showProfitLossChart(true)
                .showWinRateChart(true)
                .showTradeFrequencyChart(true)
                .showInstrumentDistributionChart(true)
                .additionalCharts(new HashMap<>())
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    private DashboardPreferences.WidgetLayout toEntityWidgetLayout(DashboardPreferencesRequest.WidgetLayout requestLayout) {
        if (requestLayout == null || requestLayout.getWidgets() == null) {
            return null;
        }
        DashboardPreferences.WidgetLayout widgetLayout = new DashboardPreferences.WidgetLayout();
        List<DashboardPreferences.WidgetLayout.Widget> widgets = new ArrayList<>();
        for (DashboardPreferencesRequest.WidgetLayout.Widget requestWidget : requestLayout.getWidgets()) {
            DashboardPreferences.WidgetLayout.Widget widget = new DashboardPreferences.WidgetLayout.Widget();
            widget.setId(requestWidget.getId());
            widget.setType(requestWidget.getType());
            widget.setRow(requestWidget.getRow());
            widget.setCol(requestWidget.getCol());
            widget.setSizeX(requestWidget.getSizeX());
            widget.setSizeY(requestWidget.getSizeY());
            widget.setConfig(requestWidget.getConfig());
            widgets.add(widget);
        }
        widgetLayout.setWidgets(widgets);
        return widgetLayout;
    }

    /**
     * Update existing preferences with new values from request
     */
    private DashboardPreferences updateExistingPreferences(DashboardPreferences existing, DashboardPreferencesRequest request) {
        existing.setDefaultMetricTypes(request.getDefaultMetricTypes());
        existing.setFavoritePortfolioIds(request.getFavoritePortfolioIds());
        existing.setDefaultTimeRange(request.getDefaultTimeRange());
        existing.setCustomDaysRange(request.getCustomDaysRange());
        existing.setShowProfitLossChart(request.isShowProfitLossChart());
        existing.setShowWinRateChart(request.isShowWinRateChart());
        existing.setShowTradeFrequencyChart(request.isShowTradeFrequencyChart());
        existing.setShowInstrumentDistributionChart(request.isShowInstrumentDistributionChart());
        existing.setAdditionalCharts(request.getAdditionalCharts());
        existing.setUpdatedAt(LocalDateTime.now());

        DashboardPreferences.WidgetLayout widgetLayout = toEntityWidgetLayout(request.getWidgetLayout());
        if (widgetLayout != null) {
            existing.setWidgetLayout(widgetLayout);
        }

        return existing;
    }

    /**
     * Create new preferences from request
     */
    private DashboardPreferences createNewPreferences(String userId, DashboardPreferencesRequest request) {
        LocalDateTime now = LocalDateTime.now();

        DashboardPreferences preferences = new DashboardPreferences();
        preferences.setId(UUID.randomUUID().toString());
        preferences.setUserId(userId);
        preferences.setDefaultMetricTypes(request.getDefaultMetricTypes());
        preferences.setFavoritePortfolioIds(request.getFavoritePortfolioIds());
        preferences.setDefaultTimeRange(request.getDefaultTimeRange());
        preferences.setCustomDaysRange(request.getCustomDaysRange());
        preferences.setShowProfitLossChart(request.isShowProfitLossChart());
        preferences.setShowWinRateChart(request.isShowWinRateChart());
        preferences.setShowTradeFrequencyChart(request.isShowTradeFrequencyChart());
        preferences.setShowInstrumentDistributionChart(request.isShowInstrumentDistributionChart());
        preferences.setAdditionalCharts(request.getAdditionalCharts());
        preferences.setCreatedAt(now);
        preferences.setUpdatedAt(now);

        DashboardPreferences.WidgetLayout widgetLayout = toEntityWidgetLayout(request.getWidgetLayout());
        if (widgetLayout != null) {
            preferences.setWidgetLayout(widgetLayout);
        }

        return preferences;
    }
}
