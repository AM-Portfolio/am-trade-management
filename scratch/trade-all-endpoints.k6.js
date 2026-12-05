import http from 'k6/http';
import { check, group, sleep } from 'k6';
import encoding from 'k6/encoding';
import { Counter, Trend } from 'k6/metrics';

const base = (__ENV.TRADE_K6_BASE_URL || 'https://am-dev.asrax.in/trade').replace(/\/+$/, '');
const token = (__ENV.TRADE_K6_TOKEN || '').trim().replace(/^Bearer[ \t]+/i, '');
const portfolio = __ENV.TRADE_K6_PORTFOLIO_ID || '';
const date = __ENV.TRADE_K6_DATE || '';
const mode = (__ENV.TRADE_K6_MODE || 'all').toLowerCase(); // 'read' | 'all'
const scenario = (__ENV.TRADE_K6_SCENARIO || 'smoke').toLowerCase(); // 'smoke' | 'baseline' | 'load' | 'stress'
const includeReset = __ENV.TRADE_K6_INCLUDE_RESET === 'yes';
const includeActuator = __ENV.TRADE_K6_INCLUDE_ACTUATOR !== 'no';

if (__ENV.TRADE_K6_SYNTHETIC !== 'yes' || !token || !portfolio || !/^\d{4}-\d{2}-\d{2}$/.test(date)) {
  throw new Error('Set TRADE_K6_TOKEN, TRADE_K6_PORTFOLIO_ID, TRADE_K6_DATE, and TRADE_K6_SYNTHETIC=yes.');
}
if (!/^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(token)) {
  throw new Error('TRADE_K6_TOKEN must be a single-line access JWT.');
}
if (!['read', 'all'].includes(mode)) {
  throw new Error('TRADE_K6_MODE must be "read" or "all".');
}

const vus = Number(__ENV.TRADE_K6_VUS || (scenario === 'stress' ? '25' : scenario === 'load' ? '5' : '1'));
if (!Number.isInteger(vus) || vus < 1 || vus > 100) {
  throw new Error('TRADE_K6_VUS must be an integer from 1 to 100.');
}

function decodeJwtSub(jwt) {
  try {
    const part = jwt.split('.')[1];
    const padded = part.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (part.length % 4)) % 4);
    const json = encoding.b64decode(padded, 'std', 's');
    const claims = JSON.parse(json);
    return claims.sub || claims.user_id || claims.userId || '';
  } catch {
    return '';
  }
}

const ownerId = (__ENV.TRADE_K6_OWNER_ID || decodeJwtSub(token) || 'k6-owner').trim();

function buildOptions() {
  const common = {
    discardResponseBodies: false,
    systemTags: ['name', 'method', 'status', 'scenario', 'check'],
    summaryTrendStats: ['med', 'p(95)', 'max'],
    thresholds: {
      http_req_failed: ['rate<0.15'],
      checks: ['rate>0.85'],
    },
  };
  if (scenario === 'smoke') {
    return { ...common, vus: 1, iterations: 1 };
  }
  if (scenario === 'baseline') {
    return { ...common, vus: 1, duration: __ENV.TRADE_K6_DURATION || '60s' };
  }
  if (scenario === 'stress') {
    return {
      ...common,
      scenarios: {
        default: {
          executor: 'ramping-vus',
          startVUs: 0,
          stages: [
            { duration: '30s', target: vus },
            { duration: __ENV.TRADE_K6_DURATION || '60s', target: vus },
            { duration: '20s', target: 0 },
          ],
          gracefulRampDown: '120s',
          gracefulStop: '120s',
        },
      },
    };
  }
  return {
    ...common,
    stages: [
      { duration: '20s', target: vus },
      { duration: '30s', target: vus },
      { duration: '10s', target: 0 },
    ],
  };
}

export const options = buildOptions();

// Static endpoint registry (init context required for K6 custom metrics)
const ENDPOINTS = [
  // Portfolio Summary (7)
  'GET /v1/portfolio-summary/by-owner',
  'GET /v1/portfolio-summary/by-owner/{ownerId}',
  'GET /v1/portfolio-summary/{portfolioId}',
  'GET /v1/portfolio-summary/{portfolioId}/asset-allocation',
  'GET /v1/portfolio-summary/{portfolioId}/performance',
  'GET /v1/portfolio-summary/compare',
  'POST /v1/portfolio-summary/{portfolioId}/recalculate',
  // Trade API v1 & v2 (9)
  'GET /v1/trades/details/portfolio/{portfolioId}',
  'GET /v2/trades/details/portfolio/{portfolioId}',
  'GET /v1/trades/filter',
  'POST /v1/trades/details/filter',
  'POST /v1/trades/details/by-ids',
  'POST /v1/trades/details',
  'PUT /v1/trades/details/{tradeId}',
  'POST /v1/trades/details/batch',
  'DELETE /v1/trades/details/{tradeId}',
  // Trade Management Calendar & Paginated (6)
  'GET /v1/trades/calendar/day',
  'GET /v1/trades/calendar/month',
  'GET /v1/trades/calendar/quarter',
  'GET /v1/trades/calendar/financial-year',
  'GET /v1/trades/calendar/custom',
  'GET /v1/trades/portfolio-details/{portfolioId}',
  // Portfolio CRUD (3)
  'POST /v1/portfolios',
  'PUT /v1/portfolios/{portfolioId}',
  'DELETE /v1/portfolios/{portfolioId}',
  // Heatmap (4)
  'GET /v1/heatmap/yearly',
  'GET /v1/heatmap/monthly',
  'GET /v1/heatmap/daily',
  'POST /v1/heatmap',
  // Comparison (4)
  'POST /v1/comparison',
  'GET /v1/comparison/portfolios',
  'GET /v1/comparison/time-periods',
  'GET /v1/comparison/strategies',
  // Metrics (4)
  'GET /v1/metrics/types',
  'POST /v1/metrics',
  'GET /v1/metrics/compare',
  'GET /v1/metrics/trends',
  // Trade Summary (8)
  'GET /v1/trade-summary/trades',
  'GET /v1/trade-summary/basic/by-owner/{ownerId}',
  'POST /v1/trade-summary',
  'GET /v1/trade-summary/basic/{id}',
  'GET /v1/trade-summary/detailed/by-basic/{basicId}',
  'GET /v1/trade-summary/detailed/{id}',
  'GET /v1/trade-summary/composite/{id}',
  'DELETE /v1/trade-summary/{id}',
  // Favorite Filters (10)
  'GET /v1/filters',
  'GET /v1/filters/default',
  'POST /v1/filters',
  'GET /v1/filters/{filterId}',
  'PUT /v1/filters/{filterId}',
  'GET /v1/filters/apply/{filterId}',
  'PUT /v1/filters/{filterId}/default',
  'POST /v1/filters/save-current',
  'DELETE /v1/filters/{filterId}',
  'DELETE /v1/filters/bulk',
  // Journal Templates (10)
  'GET /v1/journal-templates',
  'GET /v1/journal-templates/favorites',
  'GET /v1/journal-templates/recommended',
  'GET /v1/journal-templates/my-templates',
  'POST /v1/journal-templates',
  'GET /v1/journal-templates/{templateId}',
  'PUT /v1/journal-templates/{templateId}',
  'POST /v1/journal-templates/{templateId}/favorite',
  'POST /v1/journal-templates/{templateId}/use',
  'DELETE /v1/journal-templates/{templateId}',
  // Notebook (9)
  'GET /v1/notebook/tags',
  'POST /v1/notebook/tags',
  'PUT /v1/notebook/tags/{tagId}',
  'GET /v1/notebook/items',
  'POST /v1/notebook/items',
  'GET /v1/notebook/items/{itemId}',
  'PUT /v1/notebook/items/{itemId}',
  'DELETE /v1/notebook/items/{itemId}',
  'DELETE /v1/notebook/tags/{tagId}',
  // Trade Journal (27)
  'GET /v1/journal/user',
  'GET /v1/journal/date-range',
  'GET /v1/journal/summary',
  'GET /v1/journal/mistakes/summary',
  'GET /v1/journal/lessons',
  'GET /v1/journal/adherence',
  'GET /v1/journal/report-card',
  'GET /v1/journal/export',
  'POST /v1/journal/seed-demo',
  'POST /v1/journal',
  'GET /v1/journal/{entryId}',
  'GET /v1/journal/trade/{tradeId}',
  'PUT /v1/journal/{entryId}',
  'PUT /v1/journal/{entryId}/pre-plan',
  'PUT /v1/journal/{entryId}/execution',
  'PUT /v1/journal/{entryId}/post-review',
  'POST /v1/journal/{entryId}/link-trade',
  'POST /v1/journal/{entryId}/attachments',
  'GET /v1/journal/{entryId}/attachments',
  'DELETE /v1/journal/{entryId}/attachments',
  'POST /v1/journal/bulk/tags',
  'POST /v1/journal/bulk/archive',
  'POST /v1/journal/bulk/delete',
  'POST /v1/journal/from-trades',
  'POST /v1/journal/import [json]',
  'POST /v1/journal/import [multipart]',
  'DELETE /v1/journal/{entryId}',
  // Trade Replay (8)
  'POST /v1/analytics/trade-replays',
  'GET /v1/analytics/trade-replays/{replayId}',
  'GET /v1/analytics/trade-replays/symbol/{symbol}',
  'GET /v1/analytics/trade-replays/date-range',
  'GET /v1/analytics/trade-replays/portfolio/{portfolioId}',
  'GET /v1/analytics/trade-replays/strategy/{strategyId}',
  'GET /v1/analytics/trade-replays/trade/{tradeId}',
  'DELETE /v1/analytics/trade-replays/{replayId}',
  // User Preferences (3)
  'GET /v1/preferences/dashboard',
  'POST /v1/preferences/dashboard',
  'POST /v1/preferences/dashboard/reset',
  // Actuator / OpenAPI (5)
  'GET /actuator/health',
  'GET /actuator/info',
  'GET /actuator/metrics',
  'GET /actuator/prometheus',
  'GET /api-docs',
];

const epTrend = {};
const epOk = {};
const epFail = {};
const epIndex = {};

ENDPOINTS.forEach((name, idx) => {
  const key = `ep_${String(idx).padStart(3, '0')}`;
  epIndex[key] = name;
  epTrend[name] = new Trend(`${key}_dur`, true);
  epOk[name] = new Counter(`${key}_ok`);
  epFail[name] = new Counter(`${key}_fail`);
});

function authHeaders(extra = {}) {
  return { Authorization: `Bearer ${token}`, ...extra };
}

function jsonHeaders() {
  return authHeaders({ 'Content-Type': 'application/json' });
}

function hit(name, method, path, body = null, params = {}) {
  const url = `${base}${path}`;
  const merged = {
    headers: params.headers || (body !== null && typeof body === 'string' ? jsonHeaders() : authHeaders()),
    tags: { name, endpoint: name },
    redirects: 0,
    timeout: '45s',
    ...params,
  };
  const res = http.request(method, url, body, merged);
  if (epTrend[name]) {
    epTrend[name].add(res.timings.duration);
  }
  const okStatuses = merged.okStatuses || [200, 201, 204];
  const passed = check(res, {
    [`${name} ok (${okStatuses.join('/')})`]: r => okStatuses.includes(r.status),
  });
  if (passed) {
    if (epOk[name]) epOk[name].add(1);
  } else {
    if (epFail[name]) epFail[name].add(1);
  }
  return res;
}

function parseJson(res) {
  try {
    return res && res.body ? res.json() : null;
  } catch {
    return null;
  }
}

export default function () {
  const pid = encodeURIComponent(portfolio);
  const oid = encodeURIComponent(ownerId);
  const year = Number(date.slice(0, 4));
  const month = Number(date.slice(5, 7));
  const quarter = Math.ceil(month / 3);
  const fy = month >= 4 ? year + 1 : year;
  const startDate = `${year}-01-01`;
  const endDate = date;
  const runTag = `k6-${__VU}-${__ITER}-${Date.now()}`;

  let existingTradeIds = [];

  if (includeActuator) {
    group('Actuator & OpenAPI', () => {
      hit('GET /actuator/health', 'GET', '/actuator/health');
      hit('GET /actuator/info', 'GET', '/actuator/info');
      hit('GET /actuator/metrics', 'GET', '/actuator/metrics');
      hit('GET /actuator/prometheus', 'GET', '/actuator/prometheus');
      hit('GET /api-docs', 'GET', '/api-docs', null, { okStatuses: [200, 404] });
    });
  }

  group('Portfolio Summary Reads', () => {
    hit('GET /v1/portfolio-summary/by-owner', 'GET', '/v1/portfolio-summary/by-owner');
    hit('GET /v1/portfolio-summary/by-owner/{ownerId}', 'GET', `/v1/portfolio-summary/by-owner/${oid}`);
    hit('GET /v1/portfolio-summary/{portfolioId}', 'GET', `/v1/portfolio-summary/${pid}`);
    hit('GET /v1/portfolio-summary/{portfolioId}/asset-allocation', 'GET', `/v1/portfolio-summary/${pid}/asset-allocation`);
    hit('GET /v1/portfolio-summary/{portfolioId}/performance', 'GET', `/v1/portfolio-summary/${pid}/performance?startDate=${startDate}&endDate=${endDate}`);
    hit('GET /v1/portfolio-summary/compare', 'GET', `/v1/portfolio-summary/compare?portfolioIds=${pid}`);
  });

  group('Trade Reads & Filters', () => {
    const r = hit('GET /v1/trades/details/portfolio/{portfolioId}', 'GET', `/v1/trades/details/portfolio/${pid}`);
    const list = parseJson(r);
    if (Array.isArray(list)) {
      existingTradeIds = list.map(t => t && t.tradeId).filter(Boolean).slice(0, 5);
    }
    hit('GET /v2/trades/details/portfolio/{portfolioId}', 'GET', `/v2/trades/details/portfolio/${pid}?page=0&size=20`);
    hit('GET /v1/trades/filter', 'GET', `/v1/trades/filter?portfolioIds=${pid}&startDate=${startDate}&endDate=${endDate}&page=0&size=20`);
    hit('POST /v1/trades/details/filter', 'POST', '/v1/trades/details/filter?page=0&size=20', JSON.stringify({
      metricsConfig: {
        portfolioIds: [portfolio],
        dateRange: { startDate, endDate },
      },
    }));
    hit('POST /v1/trades/details/by-ids', 'POST', '/v1/trades/details/by-ids', JSON.stringify(existingTradeIds.length ? existingTradeIds : ['non-existent-id']));
  });

  group('Trade Management Calendar', () => {
    hit('GET /v1/trades/calendar/day', 'GET', `/v1/trades/calendar/day?date=${encodeURIComponent(date)}&portfolioId=${pid}`);
    hit('GET /v1/trades/calendar/month', 'GET', `/v1/trades/calendar/month?year=${year}&month=${month}&portfolioId=${pid}`);
    hit('GET /v1/trades/calendar/quarter', 'GET', `/v1/trades/calendar/quarter?year=${year}&quarter=${quarter}&portfolioId=${pid}`);
    hit('GET /v1/trades/calendar/financial-year', 'GET', `/v1/trades/calendar/financial-year?financialYear=${fy}&portfolioId=${pid}`);
    hit('GET /v1/trades/calendar/custom', 'GET', `/v1/trades/calendar/custom?startDate=${startDate}&endDate=${endDate}&portfolioId=${pid}`);
    hit('GET /v1/trades/portfolio-details/{portfolioId}', 'GET', `/v1/trades/portfolio-details/${pid}?page=0&size=20`);
  });

  group('Analytics Reads (Heatmap, Comparison, Metrics)', () => {
    hit('GET /v1/heatmap/yearly', 'GET', `/v1/heatmap/yearly?portfolioId=${pid}`);
    hit('GET /v1/heatmap/monthly', 'GET', `/v1/heatmap/monthly?portfolioId=${pid}&financialYear=${fy}`);
    hit('GET /v1/heatmap/daily', 'GET', `/v1/heatmap/daily?portfolioId=${pid}&year=${year}&month=${month}`);
    hit('POST /v1/heatmap', 'POST', '/v1/heatmap', JSON.stringify({
      portfolioIds: [portfolio],
      granularity: 'MONTHLY',
      financialYear: fy,
      includeTradeDetails: false,
    }));

    hit('POST /v1/comparison', 'POST', '/v1/comparison', JSON.stringify({
      comparisonType: 'PORTFOLIO',
      portfolioIds: [portfolio, portfolio],
      startDate,
      endDate,
    }));
    hit('GET /v1/comparison/portfolios', 'GET', `/v1/comparison/portfolios?portfolioId1=${pid}&portfolioId2=${pid}&startDate=${startDate}&endDate=${endDate}`);
    hit('GET /v1/comparison/time-periods', 'GET', `/v1/comparison/time-periods?period1Start=${startDate}&period1End=${endDate}&period2Start=${startDate}&period2End=${endDate}&portfolioId=${pid}`);
    hit('GET /v1/comparison/strategies', 'GET', `/v1/comparison/strategies?strategy1=Swing%20Trading&strategy2=Momentum&startDate=${startDate}&endDate=${endDate}`);

    hit('GET /v1/metrics/types', 'GET', '/v1/metrics/types');
    hit('POST /v1/metrics', 'POST', '/v1/metrics', JSON.stringify({
      portfolioIds: [portfolio],
      metricTypes: ['PERFORMANCE', 'RISK'],
      dateRange: { startDate, endDate },
      includeTradeDetails: false,
    }));
    hit('GET /v1/metrics/compare', 'GET', `/v1/metrics/compare?portfolioIds=${pid}&metricTypes=PERFORMANCE&firstPeriodStart=${startDate}&firstPeriodEnd=${endDate}&secondPeriodStart=${startDate}&secondPeriodEnd=${endDate}`);
    hit('GET /v1/metrics/trends', 'GET', `/v1/metrics/trends?portfolioIds=${pid}&metricTypes=PERFORMANCE&startDate=${startDate}&endDate=${endDate}&interval=MONTH`);
  });

  group('Read-only Collection Listings', () => {
    hit('GET /v1/trade-summary/trades', 'GET', `/v1/trade-summary/trades?periodType=DAY&startDate=${encodeURIComponent(date)}&portfolioId=${pid}`);
    hit('GET /v1/trade-summary/basic/by-owner/{ownerId}', 'GET', `/v1/trade-summary/basic/by-owner/${oid}`);
    hit('GET /v1/filters', 'GET', '/v1/filters');
    hit('GET /v1/filters/default', 'GET', '/v1/filters/default', null, { okStatuses: [200, 404] });
    hit('GET /v1/journal-templates', 'GET', '/v1/journal-templates');
    hit('GET /v1/journal-templates/favorites', 'GET', '/v1/journal-templates/favorites');
    hit('GET /v1/journal-templates/recommended', 'GET', '/v1/journal-templates/recommended');
    hit('GET /v1/journal-templates/my-templates', 'GET', '/v1/journal-templates/my-templates');
    hit('GET /v1/notebook/tags', 'GET', '/v1/notebook/tags');
    hit('GET /v1/notebook/items', 'GET', '/v1/notebook/items');
    hit('GET /v1/journal/user', 'GET', '/v1/journal/user?page=0&size=20');
    hit('GET /v1/journal/date-range', 'GET', `/v1/journal/date-range?startDate=${startDate}&endDate=${endDate}&page=0&size=20`);
    hit('GET /v1/journal/summary', 'GET', `/v1/journal/summary?startDate=${startDate}&endDate=${endDate}`);
    hit('GET /v1/journal/mistakes/summary', 'GET', `/v1/journal/mistakes/summary?startDate=${startDate}&endDate=${endDate}`);
    hit('GET /v1/journal/lessons', 'GET', `/v1/journal/lessons?startDate=${startDate}&endDate=${endDate}&limit=10`);
    hit('GET /v1/journal/adherence', 'GET', `/v1/journal/adherence?startDate=${startDate}&endDate=${endDate}`);
    hit('GET /v1/journal/report-card', 'GET', `/v1/journal/report-card?startDate=${startDate}&endDate=${endDate}`);
    hit('GET /v1/journal/export', 'GET', `/v1/journal/export?startDate=${startDate}&endDate=${endDate}`);
    hit('GET /v1/analytics/trade-replays/symbol/{symbol}', 'GET', '/v1/analytics/trade-replays/symbol/RELIANCE');
    hit('GET /v1/analytics/trade-replays/date-range', 'GET', `/v1/analytics/trade-replays/date-range?startDate=${startDate}T00:00:00&endDate=${endDate}T23:59:59`);
    hit('GET /v1/analytics/trade-replays/portfolio/{portfolioId}', 'GET', `/v1/analytics/trade-replays/portfolio/${pid}`);
    hit('GET /v1/analytics/trade-replays/strategy/{strategyId}', 'GET', '/v1/analytics/trade-replays/strategy/Swing%20Trading');
    hit('GET /v1/analytics/trade-replays/trade/{tradeId}', 'GET', `/v1/analytics/trade-replays/trade/${encodeURIComponent(existingTradeIds[0] || 'non-existent')}`);
    hit('GET /v1/journal/trade/{tradeId}', 'GET', `/v1/journal/trade/${encodeURIComponent(existingTradeIds[0] || 'non-existent')}`);
    hit('GET /v1/preferences/dashboard', 'GET', '/v1/preferences/dashboard');
  });

  if (mode === 'all') {
    group('Disposable Portfolio & Trade CRUD', () => {
      const pRes = hit('POST /v1/portfolios', 'POST', '/v1/portfolios', JSON.stringify({
        name: `K6 SPT ${runTag}`,
        description: 'Disposable K6 SPT portfolio',
        currency: 'INR',
        initialCapital: 100000,
        kind: 'BROKER',
      }));
      const createdP = parseJson(pRes);
      const tempPortfolioId = createdP && createdP.portfolioId;

      if (tempPortfolioId) {
        const tpid = encodeURIComponent(tempPortfolioId);
        hit('PUT /v1/portfolios/{portfolioId}', 'PUT', `/v1/portfolios/${tpid}`, JSON.stringify({
          name: `K6 SPT ${runTag} Updated`,
          description: 'Updated disposable K6 SPT portfolio',
          currency: 'INR',
          initialCapital: 150000,
        }));

        const tradePayload = {
          portfolioId: tempPortfolioId,
          instrumentInfo: {
            symbol: 'RELIANCE',
            isin: 'INE002A01018',
            exchange: 'NSE',
            segment: 'EQUITY',
            series: 'EQ',
            currency: 'INR',
            lotSize: '1',
          },
          strategy: 'K6 SPT',
          status: 'OPEN',
          tradePositionType: 'LONG',
          entryInfo: {
            timestamp: `${date}T10:15:00`,
            price: 2500.0,
            quantity: 1,
            totalValue: 2500.0,
            fees: 1.0,
            reason: 'K6 SPT disposable trade',
          },
        };
        const tRes = hit('POST /v1/trades/details', 'POST', '/v1/trades/details', JSON.stringify(tradePayload));
        const createdT = parseJson(tRes);
        const tempTradeId = createdT && createdT.tradeId;

        if (tempTradeId) {
          hit('PUT /v1/trades/details/{tradeId}', 'PUT', `/v1/trades/details/${encodeURIComponent(tempTradeId)}`, JSON.stringify({
            ...tradePayload,
            tradeId: tempTradeId,
            strategy: 'K6 SPT Updated',
          }));
          hit('POST /v1/trades/details/batch', 'POST', '/v1/trades/details/batch', JSON.stringify([{
            ...tradePayload,
            tradeId: tempTradeId,
          }]));

          // Journal import & from-trades using disposable trade
          const ftRes = hit('POST /v1/journal/from-trades', 'POST', '/v1/journal/from-trades', JSON.stringify({
            tradeIds: [tempTradeId],
            journalStatus: 'DRAFT',
          }));
          const ftCreated = parseJson(ftRes);
          if (Array.isArray(ftCreated)) {
            ftCreated.forEach(e => {
              if (e && e.id) {
                hit('DELETE /v1/journal/{entryId}', 'DELETE', `/v1/journal/${encodeURIComponent(e.id)}`);
              }
            });
          }

          hit('POST /v1/journal/import [json]', 'POST', '/v1/journal/import', JSON.stringify({
            csv: `tradeId\n${tempTradeId}`,
            createJournalStubs: false,
          }));
          hit('POST /v1/journal/import [multipart]', 'POST', '/v1/journal/import?createJournalStubs=false', {
            file: http.file(`tradeId\n${tempTradeId}`, 'k6-import.csv', 'text/csv'),
          }, { headers: authHeaders() });

          hit('DELETE /v1/trades/details/{tradeId}', 'DELETE', `/v1/trades/details/${encodeURIComponent(tempTradeId)}`);
        }

        hit('POST /v1/portfolio-summary/{portfolioId}/recalculate', 'POST', `/v1/portfolio-summary/${tpid}/recalculate`);
        hit('DELETE /v1/portfolios/{portfolioId}', 'DELETE', `/v1/portfolios/${tpid}?deleteTrades=true`, null, {
          okStatuses: [200, 204, 503],
        });
      }
    });

    group('Disposable Favorite Filters CRUD', () => {
      const f1Res = hit('POST /v1/filters', 'POST', '/v1/filters', JSON.stringify({
        name: `K6 Filter ${runTag}`,
        description: 'Disposable K6 filter',
        isDefault: false,
        filterConfig: { portfolioIds: [portfolio], metricTypes: ['PERFORMANCE'] },
      }));
      const f1 = parseJson(f1Res);
      const f1Id = f1 && f1.id;

      const f2Res = hit('POST /v1/filters/save-current', 'POST', `/v1/filters/save-current?name=${encodeURIComponent('K6 Current ' + runTag)}&isDefault=false`, JSON.stringify({
        portfolioIds: [portfolio],
        metricTypes: ['PERFORMANCE'],
      }));
      const f2 = parseJson(f2Res);
      const f2Id = f2 && f2.id;

      if (f1Id) {
        const fid = encodeURIComponent(f1Id);
        hit('GET /v1/filters/{filterId}', 'GET', `/v1/filters/${fid}`);
        hit('PUT /v1/filters/{filterId}', 'PUT', `/v1/filters/${fid}`, JSON.stringify({
          name: `K6 Filter ${runTag} Updated`,
          description: 'Updated',
          isDefault: false,
          filterConfig: { portfolioIds: [portfolio], metricTypes: ['PERFORMANCE', 'RISK'] },
        }));
        hit('GET /v1/filters/apply/{filterId}', 'GET', `/v1/filters/apply/${fid}?portfolioIds=${pid}`);
        if (includeReset) {
          hit('PUT /v1/filters/{filterId}/default', 'PUT', `/v1/filters/${fid}/default`);
        }
        hit('DELETE /v1/filters/{filterId}', 'DELETE', `/v1/filters/${fid}`);
      }
      if (f2Id) {
        hit('DELETE /v1/filters/bulk', 'DELETE', '/v1/filters/bulk', JSON.stringify({ filterIds: [f2Id] }));
      }
    });

    group('Disposable Notebook CRUD', () => {
      const tagRes = hit('POST /v1/notebook/tags', 'POST', '/v1/notebook/tags', JSON.stringify({
        name: `k6-tag-${runTag}`,
        color: '#4F46E5',
        description: 'Disposable K6 tag',
      }));
      const tag = parseJson(tagRes);
      const tagId = tag && tag.id;

      if (tagId) {
        hit('PUT /v1/notebook/tags/{tagId}', 'PUT', `/v1/notebook/tags/${encodeURIComponent(tagId)}`, JSON.stringify({
          name: `k6-tag-${runTag}-upd`,
          color: '#10B981',
          description: 'Updated',
        }));
      }

      const itemRes = hit('POST /v1/notebook/items', 'POST', '/v1/notebook/items', JSON.stringify({
        type: 'NOTE',
        title: `K6 Note ${runTag}`,
        content: 'Disposable K6 note',
        tagIds: tagId ? [tagId] : [],
      }));
      const item = parseJson(itemRes);
      const itemId = item && item.id;

      if (itemId) {
        const iid = encodeURIComponent(itemId);
        hit('GET /v1/notebook/items/{itemId}', 'GET', `/v1/notebook/items/${iid}`);
        hit('PUT /v1/notebook/items/{itemId}', 'PUT', `/v1/notebook/items/${iid}`, JSON.stringify({
          type: 'NOTE',
          title: `K6 Note ${runTag} Updated`,
          content: 'Updated K6 note',
          tagIds: tagId ? [tagId] : [],
        }));
        hit('DELETE /v1/notebook/items/{itemId}', 'DELETE', `/v1/notebook/items/${iid}`);
      }

      if (tagId) {
        hit('DELETE /v1/notebook/tags/{tagId}', 'DELETE', `/v1/notebook/tags/${encodeURIComponent(tagId)}`);
      }
    });

    group('Disposable Journal & Templates CRUD', () => {
      const tplRes = hit('POST /v1/journal-templates', 'POST', '/v1/journal-templates', JSON.stringify({
        name: `K6 Template ${runTag}`,
        description: 'Disposable K6 template',
        category: 'CUSTOM',
        fields: [{ fieldId: 'notes', fieldLabel: 'Notes', fieldType: 'TEXT', required: false }],
      }));
      const tpl = parseJson(tplRes);
      const tplId = tpl && tpl.id;

      if (tplId) {
        const tid = encodeURIComponent(tplId);
        hit('GET /v1/journal-templates/{templateId}', 'GET', `/v1/journal-templates/${tid}`);
        hit('PUT /v1/journal-templates/{templateId}', 'PUT', `/v1/journal-templates/${tid}`, JSON.stringify({
          name: `K6 Template ${runTag} Updated`,
          description: 'Updated',
          category: 'CUSTOM',
          fields: [{ fieldId: 'notes', fieldLabel: 'Notes', fieldType: 'TEXT', required: false }],
        }));
        hit('POST /v1/journal-templates/{templateId}/favorite', 'POST', `/v1/journal-templates/${tid}/favorite`);
        const usedRes = hit('POST /v1/journal-templates/{templateId}/use', 'POST', `/v1/journal-templates/${tid}/use`, JSON.stringify({
          templateId: tplId,
          customTitle: `K6 Used ${runTag}`,
          fieldValues: { notes: 'K6 test' },
        }));
        const usedEntry = parseJson(usedRes);
        if (usedEntry && usedEntry.id) {
          hit('DELETE /v1/journal/{entryId}', 'DELETE', `/v1/journal/${encodeURIComponent(usedEntry.id)}`);
        }
        hit('DELETE /v1/journal-templates/{templateId}', 'DELETE', `/v1/journal-templates/${tid}`);
      }

      const jRes = hit('POST /v1/journal', 'POST', '/v1/journal', JSON.stringify({
        title: `K6 Journal ${runTag}`,
        content: 'Disposable K6 journal entry',
        entryType: 'GENERAL',
        journalStatus: 'DRAFT',
        symbol: 'RELIANCE',
        entryDate: `${date}T10:15:00`,
      }));
      const jEntry = parseJson(jRes);
      const entryId = jEntry && jEntry.id;

      if (entryId) {
        const eid = encodeURIComponent(entryId);
        hit('GET /v1/journal/{entryId}', 'GET', `/v1/journal/${eid}`);
        hit('PUT /v1/journal/{entryId}', 'PUT', `/v1/journal/${eid}`, JSON.stringify({
          title: `K6 Journal ${runTag} Updated`,
          content: 'Updated K6 journal entry',
          entryType: 'GENERAL',
          journalStatus: 'DRAFT',
          symbol: 'RELIANCE',
          entryDate: `${date}T10:15:00`,
        }));
        hit('PUT /v1/journal/{entryId}/pre-plan', 'PUT', `/v1/journal/${eid}/pre-plan`, JSON.stringify({
          thesis: 'K6 test thesis',
          plannedEntryPrice: 2500,
        }));
        hit('PUT /v1/journal/{entryId}/execution', 'PUT', `/v1/journal/${eid}/execution`, JSON.stringify({
          actualEntryPrice: 2500,
          executionNotes: 'K6 test execution',
        }));
        hit('PUT /v1/journal/{entryId}/post-review', 'PUT', `/v1/journal/${eid}/post-review?markCompleted=false`, JSON.stringify({
          whatWentWell: 'K6 test',
          lessonsLearned: 'None',
        }));
        if (existingTradeIds.length) {
          hit('POST /v1/journal/{entryId}/link-trade', 'POST', `/v1/journal/${eid}/link-trade`, JSON.stringify({
            tradeId: existingTradeIds[0],
          }));
        }
        const attUrl = `https://example.invalid/k6/${runTag}.png`;
        hit('POST /v1/journal/{entryId}/attachments', 'POST', `/v1/journal/${eid}/attachments`, JSON.stringify({
          fileName: 'k6.png',
          fileUrl: attUrl,
          fileType: 'IMAGE',
          description: 'K6 attachment',
        }));
        hit('GET /v1/journal/{entryId}/attachments', 'GET', `/v1/journal/${eid}/attachments`);
        hit('DELETE /v1/journal/{entryId}/attachments', 'DELETE', `/v1/journal/${eid}/attachments?fileUrl=${encodeURIComponent(attUrl)}`);
        hit('POST /v1/journal/bulk/tags', 'POST', '/v1/journal/bulk/tags', JSON.stringify({
          entryIds: [entryId],
          tagIds: [],
        }));
        hit('POST /v1/journal/bulk/archive', 'POST', '/v1/journal/bulk/archive', JSON.stringify({
          entryIds: [entryId],
        }));
        hit('POST /v1/journal/bulk/delete', 'POST', '/v1/journal/bulk/delete', JSON.stringify({
          entryIds: [entryId],
        }));
      }

      if (includeReset) {
        hit('POST /v1/journal/seed-demo', 'POST', '/v1/journal/seed-demo');
      }
    });

    group('Disposable Trade Replay CRUD', () => {
      const repRes = hit('POST /v1/analytics/trade-replays', 'POST', '/v1/analytics/trade-replays', JSON.stringify({
        symbol: 'RELIANCE',
        entryDate: `${date}T09:30:00`,
        exitDate: `${date}T15:15:00`,
        entryPrice: 2500.0,
        exitPrice: 2510.0,
        side: 'BUY',
        positionSize: 1,
        portfolioId: portfolio,
        strategyId: 'K6 SPT',
        originalTradeId: existingTradeIds[0] || runTag,
      }));
      const rep = parseJson(repRes);
      const repId = rep && (rep.id || rep.replayId);
      if (repId) {
        const rid = encodeURIComponent(repId);
        hit('GET /v1/analytics/trade-replays/{replayId}', 'GET', `/v1/analytics/trade-replays/${rid}`);
        hit('DELETE /v1/analytics/trade-replays/{replayId}', 'DELETE', `/v1/analytics/trade-replays/${rid}`);
      }
    });

    group('Disposable Trade Summary CRUD', () => {
      const tsRes = hit('POST /v1/trade-summary', 'POST', '/v1/trade-summary', JSON.stringify({
        name: `K6 Summary ${runTag}`,
        description: 'Disposable K6 summary',
        ownerId,
        active: true,
        currency: 'INR',
        portfolioIds: [portfolio],
        totalTradeCount: 0,
        winningTradeCount: 0,
        losingTradeCount: 0,
      }));
      const ts = parseJson(tsRes);
      const tsId = ts && ts.id;
      if (tsId) {
        const sid = encodeURIComponent(tsId);
        hit('GET /v1/trade-summary/basic/{id}', 'GET', `/v1/trade-summary/basic/${sid}`);
        hit('GET /v1/trade-summary/detailed/by-basic/{basicId}', 'GET', `/v1/trade-summary/detailed/by-basic/${sid}`, null, { okStatuses: [200, 404] });
        if (ts.detailedMetricsId) {
          hit('GET /v1/trade-summary/detailed/{id}', 'GET', `/v1/trade-summary/detailed/${encodeURIComponent(ts.detailedMetricsId)}`);
        }
        hit('GET /v1/trade-summary/composite/{id}', 'GET', `/v1/trade-summary/composite/${sid}`);
        hit('DELETE /v1/trade-summary/{id}', 'DELETE', `/v1/trade-summary/${sid}`);
      }
    });

    group('User Preferences', () => {
      const currentRes = hit('GET /v1/preferences/dashboard', 'GET', '/v1/preferences/dashboard');
      const current = parseJson(currentRes);
      const prefPayload = {
        defaultMetricTypes: (current && Array.isArray(current.defaultMetricTypes) && current.defaultMetricTypes.length)
          ? current.defaultMetricTypes
          : ['PERFORMANCE', 'RISK'],
        favoritePortfolioIds: (current && Array.isArray(current.favoritePortfolioIds)) ? current.favoritePortfolioIds : [portfolio],
        defaultTimeRange: (current && current.defaultTimeRange) || 'MONTHLY',
        showProfitLossChart: current && typeof current.showProfitLossChart === 'boolean' ? current.showProfitLossChart : true,
        showWinRateChart: current && typeof current.showWinRateChart === 'boolean' ? current.showWinRateChart : true,
        showTradeFrequencyChart: current && typeof current.showTradeFrequencyChart === 'boolean' ? current.showTradeFrequencyChart : true,
        showInstrumentDistributionChart: current && typeof current.showInstrumentDistributionChart === 'boolean' ? current.showInstrumentDistributionChart : true,
      };
      hit('POST /v1/preferences/dashboard', 'POST', '/v1/preferences/dashboard', JSON.stringify(prefPayload));
      if (includeReset) {
        hit('POST /v1/preferences/dashboard/reset', 'POST', '/v1/preferences/dashboard/reset');
        hit('POST /v1/preferences/dashboard', 'POST', '/v1/preferences/dashboard', JSON.stringify(prefPayload));
      }
    });
  }

  sleep(0.5);
}

function fmtMs(v) {
  if (v === undefined || v === null || Number.isNaN(v)) return '-';
  return v >= 1000 ? `${(v / 1000).toFixed(2)}s` : `${v.toFixed(1)}ms`;
}

export function handleSummary(data) {
  const rows = [];
  for (const [key, epName] of Object.entries(epIndex)) {
    const dur = data.metrics[`${key}_dur`];
    if (!dur || !dur.values || dur.values.count === 0) continue;
    const ok = (data.metrics[`${key}_ok`] && data.metrics[`${key}_ok`].values.count) || 0;
    const fail = (data.metrics[`${key}_fail`] && data.metrics[`${key}_fail`].values.count) || 0;
    rows.push({
      endpoint: epName,
      count: ok + fail,
      ok,
      fail,
      medMs: dur.values.med,
      p95Ms: dur.values['p(95)'],
      maxMs: dur.values.max,
    });
  }

  rows.sort((a, b) => (b.p95Ms || 0) - (a.p95Ms || 0));

  const lines = [];
  lines.push('');
  lines.push(`=== Trade Management K6 SPT Summary (mode=${mode}, scenario=${scenario}, vus=${vus}, tested=${rows.length}/${ENDPOINTS.length}) ===`);
  lines.push(`${'ENDPOINT'.padEnd(56)} ${'N'.padStart(4)} ${'OK'.padStart(4)} ${'FAIL'.padStart(4)} ${'MED'.padStart(9)} ${'P95'.padStart(9)} ${'MAX'.padStart(9)}`);
  lines.push('-'.repeat(100));
  for (const r of rows) {
    lines.push(
      `${r.endpoint.padEnd(56)} ${String(r.count).padStart(4)} ${String(r.ok).padStart(4)} ${String(r.fail).padStart(4)} ${fmtMs(r.medMs).padStart(9)} ${fmtMs(r.p95Ms).padStart(9)} ${fmtMs(r.maxMs).padStart(9)}`
    );
  }
  lines.push('');

  const httpDur = data.metrics.http_req_duration && data.metrics.http_req_duration.values;
  const httpReqs = data.metrics.http_reqs && data.metrics.http_reqs.values;
  const httpFailed = data.metrics.http_req_failed && data.metrics.http_req_failed.values;
  if (httpDur && httpReqs) {
    lines.push(`Overall: reqs=${httpReqs.count} (${httpReqs.rate.toFixed(2)}/s), failed_rate=${((httpFailed ? httpFailed.rate : 0) * 100).toFixed(2)}%, med=${fmtMs(httpDur.med)}, p95=${fmtMs(httpDur['p(95)'])}, max=${fmtMs(httpDur.max)}`);
  }

  const summaryPath = __ENV.TRADE_K6_SUMMARY_PATH || 'scratch/k6-all-endpoints-summary.json';

  return {
    stdout: lines.join('\n') + '\n',
    [summaryPath]: JSON.stringify({
      generatedAt: new Date().toISOString(),
      base,
      mode,
      scenario,
      vus,
      testedEndpoints: rows.length,
      totalRegistryEndpoints: ENDPOINTS.length,
      endpoints: rows,
    }, null, 2),
  };
}
