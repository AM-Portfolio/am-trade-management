import http from 'k6/http';
import { check, sleep } from 'k6';

const base = 'https://am-dev.asrax.in/trade';
const token = (__ENV.TRADE_K6_TOKEN || '').trim().replace(/^Bearer[ \t]+/i, '');
const portfolio = __ENV.TRADE_K6_PORTFOLIO_ID;
const date = __ENV.TRADE_K6_DATE;
if (__ENV.TRADE_K6_SYNTHETIC !== 'yes' || !token || !portfolio || !/^\d{4}-\d{2}-\d{2}$/.test(date || '')) {
  throw new Error('Set TRADE_K6_TOKEN, TRADE_K6_PORTFOLIO_ID, TRADE_K6_DATE, and TRADE_K6_SYNTHETIC=yes for a disposable dev fixture.');
}
if (!/^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(token)) {
  throw new Error('TRADE_K6_TOKEN must be a single-line access JWT. Paste the token from the browser request Authorization header.');
}

const vus = Number(__ENV.TRADE_K6_VUS || '100');
if (!Number.isInteger(vus) || vus < 1 || vus > 100) {
  throw new Error('TRADE_K6_VUS must be an integer from 1 to 100.');
}

const inventorySuite = __ENV.TRADE_K6_INVENTORY_SUITE === 'yes';
const id = encodeURIComponent(portfolio);
const year = Number(date.slice(0, 4));
const month = Number(date.slice(5, 7));
const quarter = Math.ceil(month / 3);
const financialYear = year + Number(month >= 4);
const range = `startDate=${date}&endDate=${date}`;
const routes = inventorySuite ? [
  ['GET /v1/trades/details/portfolio/{portfolioId}', `/v1/trades/details/portfolio/${id}`],
  ['GET /v2/trades/details/portfolio/{portfolioId}', `/v2/trades/details/portfolio/${id}?size=20`],
  ['GET /v1/trades/portfolio-details/{portfolioId}', `/v1/trades/portfolio-details/${id}?size=20`],
  ['GET /v1/trades/filter', `/v1/trades/filter?portfolioIds=${id}&${range}&size=20`],
  ['GET /v1/trades/calendar/latest-activity', `/v1/trades/calendar/latest-activity?portfolioId=${id}`],
  ['GET /v1/trades/calendar/day', `/v1/trades/calendar/day?date=${date}&portfolioId=${id}`],
  ['GET /v1/trades/calendar/month', `/v1/trades/calendar/month?year=${year}&month=${month}&portfolioId=${id}`],
  ['GET /v1/trades/calendar/quarter', `/v1/trades/calendar/quarter?year=${year}&quarter=${quarter}&portfolioId=${id}`],
  ['GET /v1/trades/calendar/financial-year', `/v1/trades/calendar/financial-year?financialYear=${financialYear}&portfolioId=${id}`],
  ['GET /v1/trades/calendar/custom', `/v1/trades/calendar/custom?${range}&portfolioId=${id}`],
  ['GET /v1/trade-summary/trades', `/v1/trade-summary/trades?periodType=DAY&startDate=${date}&portfolioId=${id}`],
  ['GET /v1/portfolio-summary/{portfolioId}', `/v1/portfolio-summary/${id}`],
  ['GET /v1/portfolio-summary/{portfolioId}/asset-allocation', `/v1/portfolio-summary/${id}/asset-allocation`],
  ['GET /v1/portfolio-summary/{portfolioId}/performance', `/v1/portfolio-summary/${id}/performance?${range}`],
  ['GET /v1/heatmap/yearly', `/v1/heatmap/yearly?portfolioId=${id}`],
  ['GET /v1/heatmap/monthly', `/v1/heatmap/monthly?portfolioId=${id}&financialYear=${year}`],
  ['GET /v1/heatmap/daily', `/v1/heatmap/daily?portfolioId=${id}&year=${year}&month=${month}`],
  ['GET /v1/metrics/types', '/v1/metrics/types'],
  ['GET /v1/analytics/trade-replays/portfolio/{portfolioId}', `/v1/analytics/trade-replays/portfolio/${id}`],
] : [
  ...(__ENV.TRADE_K6_FIXTURE_ONLY === 'yes' ? [] : [
    ['trade-portfolio-list', '/v1/portfolio-summary/by-owner'],
  ]),
  ['trade-holdings', `/v1/trades/details/portfolio/${id}`],
  ['trade-calendar-day', `/v1/trades/calendar/day?date=${encodeURIComponent(date)}&portfolioId=${id}`],
];

export const options = {
  discardResponseBodies: true,
  systemTags: ['name', 'method', 'status', 'scenario', 'check'],
  stages: [
    { duration: '30s', target: vus },
    { duration: '30s', target: vus },
    { duration: '15s', target: 0 },
  ],
  summaryTrendStats: ['med', 'p(95)', 'max'],
  thresholds: {
    // Let the 30-second ramp and the first 15 seconds at target load generate samples.
    [inventorySuite ? 'http_req_failed{phase:load}' : 'http_req_failed']:
      [{ threshold: 'rate<0.05', abortOnFail: true, delayAbortEval: '45s' }],
    checks: ['rate>0.95'],
    ...Object.fromEntries(routes.map(([name]) => [
      `http_req_duration{name:${name}}`, [name === 'trade-portfolio-list' ? 'p(95)<500' : 'p(95)<1000'],
    ])),
    ...(inventorySuite ? Object.fromEntries(routes.flatMap(([name]) => [
      [`http_reqs{name:${name}}`, ['count>0']],
      [`http_req_failed{name:${name}}`, ['rate<0.05']],
    ])) : {}),
  },
};

export function setup() {
  if (!inventorySuite) return;
  const fixtureHeaders = { Authorization: `Bearer ${token}` };
  const smoke = routes.map(([name, route]) => {
    const response = http.get(base + route, { headers: fixtureHeaders, tags: { name: `preflight ${name}` }, redirects: 0, timeout: '20s' });
    console.log(`Coverage preflight ${name} HTTP ${response.status}`);
    return response.status === 200;
  });
  return { runnable: smoke.flatMap((ok, index) => ok ? [index] : []) };
}

export default function (data) {
  const runnable = inventorySuite
    ? data.runnable.length ? [routes[data.runnable[(__VU - 1 + __ITER) % data.runnable.length]]] : []
    : routes;
  for (const [name, route] of runnable) {
    const response = http.get(base + route, {
      headers: { Authorization: `Bearer ${token}` },
      tags: { name, phase: 'load' },
      redirects: 0,
      timeout: '45s',
    });
    check(response, { [`${name} returned 200`]: res => res.status === 200 });
  }
  sleep(1);
}
