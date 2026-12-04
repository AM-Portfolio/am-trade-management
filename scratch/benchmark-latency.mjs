import { readFileSync } from 'node:fs';
import { performance } from 'node:perf_hooks';

const readJson = path => JSON.parse(readFileSync(path, 'utf8').replace(/^\uFEFF/, ''));
const inventory = readJson(new URL('./latency-endpoints.json', import.meta.url));
const [mode, fixturesPath] = process.argv.slice(2);
if (!['--validate', '--run'].includes(mode) || !fixturesPath) {
  throw new Error('Usage: node scratch/benchmark-latency.mjs --validate|--run path/to/fixtures.json');
}
const cases = readJson(fixturesPath);
const covered = new Set();
const plans = [];
for (const scenario of cases) {
  const { endpoint, media = null, profile, phase, samples } = scenario;
  const route = inventory.find(row => `${row.method} ${row.path}` === endpoint && row.media === media);
  if (!route || typeof profile !== 'string' || !/^[a-z0-9-]+$/.test(profile) ||
      !['cold', 'warm', 'missing-symbol'].includes(phase) || !Array.isArray(samples) || samples.length < 10) {
    throw new Error('Each case needs an inventory endpoint, applicable media type, profile, phase and at least 10 samples');
  }
  const key = JSON.stringify([endpoint, media, profile, phase]);
  if (covered.has(key)) throw new Error(`Duplicate fixture case for ${endpoint}`);
  covered.add(key);
  for (const sample of samples) {
    const { path, status, json, multipart, headers: sampleHeaders } = sample;
    if (typeof path !== 'string' || !path.startsWith('/') || path.startsWith('//') || /[{}\\]/.test(path) ||
        !Number.isInteger(status) || status < 100 || status > 599 ||
        (json !== undefined && multipart !== undefined) ||
        (media === 'application/json' && json === undefined) ||
        (media === 'multipart/form-data' && !multipart) ||
        (sampleHeaders && Object.keys(sampleHeaders).some(name => !['accept'].includes(name.toLowerCase())))) {
      throw new Error(`Invalid sample for ${endpoint}`);
    }
    const parsed = new URL(path, 'https://synthetic.invalid');
    const template = route.path.split('/').map(segment => segment.startsWith('{')
      ? '[^/]+' : segment.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('/');
    if (parsed.origin !== 'https://synthetic.invalid' || !new RegExp(`^${template}$`).test(parsed.pathname)) {
      throw new Error(`Sample path does not match ${endpoint}`);
    }
  }
  if (phase === 'cold' && (samples.some(sample => typeof sample.coldFixture !== 'string' || !sample.coldFixture.trim()) ||
      new Set(samples.map(sample => sample.coldFixture)).size !== samples.length)) {
    throw new Error(`Cold case for ${endpoint} needs a different pre-staged coldFixture label per sample`);
  }
  plans.push({ route, profile, phase, samples });
}
const gaps = [];
for (const route of inventory) {
  const endpoint = `${route.method} ${route.path}`;
  const candidates = plans.filter(plan => plan.route === route);
  if (!candidates.length) {
    gaps.push([endpoint, route.media]);
    continue;
  }
  if (/portfolio|calendar|replay|holdings/i.test(route.path) && !route.path.startsWith('/actuator')) {
    for (const profile of ['small', 'medium', 'large']) {
      for (const phase of ['cold', 'warm']) {
        if (!candidates.some(plan => plan.profile === profile && plan.phase === phase)) {
          gaps.push([endpoint, route.media, profile, phase]);
        }
      }
    }
  }
  if (/\/trades\/(details\/portfolio|calendar)/.test(route.path) &&
      !candidates.some(plan => plan.phase === 'missing-symbol')) {
    gaps.push([endpoint, route.media, 'missing-symbol']);
  }
}
if (gaps.length || mode === '--validate') {
  console.log(JSON.stringify({ cases: plans.length, uncovered: gaps }, null, 2));
  if (gaps.length) process.exitCode = 1;
  process.exit();
}

const base = new URL(process.env.BENCH_BASE_URL);
if (!['http:', 'https:'].includes(base.protocol) || base.username || base.password ||
    process.env.BENCH_SYNTHETIC_FIXTURES !== 'yes') {
  throw new Error('Set BENCH_BASE_URL and BENCH_SYNTHETIC_FIXTURES=yes for a disposable test environment');
}
const token = process.env.BENCH_BEARER_TOKEN;
const percentile = (sorted, p) => sorted[Math.ceil(sorted.length * p) - 1];
const round = n => Math.round(n * 10) / 10;
for (const { route, profile, phase, samples } of plans) {
  const times = [], firstByte = [], bytes = [];
  const statuses = {};
  let failures = 0;
  for (const sample of samples) {
    const headers = new Headers(sample.headers);
    if (token) headers.set('Authorization', `Bearer ${token}`);
    let body;
    if (sample.json !== undefined) {
      headers.set('Content-Type', 'application/json');
      body = JSON.stringify(sample.json);
    }
    if (sample.multipart) {
      body = new FormData();
      for (const [name, value] of Object.entries(sample.multipart)) {
        if (typeof value === 'string') body.append(name, value);
        else body.append(name, new Blob([value.text], { type: value.type }), value.filename);
      }
    }
    const started = performance.now();
    let status = 'request_failed';
    try {
      const url = new URL(base.pathname.replace(/\/$/, '') + sample.path, base.origin);
      if (url.origin !== base.origin) throw new Error('Fixture escaped benchmark origin');
      const response = await fetch(url, { method: route.method, headers, body,
        redirect: 'manual', signal: AbortSignal.timeout(60000) });
      const headersAt = performance.now();
      const size = (await response.arrayBuffer()).byteLength;
      status = String(response.status);
      if (response.status === sample.status) {
        times.push(performance.now() - started);
        firstByte.push(headersAt - started);
        bytes.push(size);
      } else failures++;
    } catch {
      failures++;
    }
    statuses[status] = (statuses[status] || 0) + 1;
  }
  times.sort((a, b) => a - b);
  firstByte.sort((a, b) => a - b);
  bytes.sort((a, b) => a - b);
  console.log(JSON.stringify({
    method: route.method, path: route.path, media: route.media, profile, phase,
    accepted: times.length, failures, statuses,
    p50Ms: times.length ? round(percentile(times, .50)) : null,
    p95Ms: times.length ? round(percentile(times, .95)) : null,
    maxMs: times.length ? round(times.at(-1)) : null,
    p95HeadersMs: firstByte.length ? round(percentile(firstByte, .95)) : null,
    medianBytes: bytes.length ? percentile(bytes, .50) : null,
  }));
  if (failures) process.exitCode = 1;
}
