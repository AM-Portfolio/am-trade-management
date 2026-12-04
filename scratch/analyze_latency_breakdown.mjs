import { readFileSync } from 'node:fs';

const traces = JSON.parse(readFileSync(process.argv[2], 'utf8'));
const round = n => Math.round(n * 1000) / 1000;
const categories = ['HTTP/controller', 'Security/middleware', 'Service/orchestration', 'Database',
  'Cache', 'Config/metadata', 'External provider/downstream'];
const reports = traces.map(trace => {
  const counts = Object.fromEntries(categories.map(label => [label, 0]));
  const grouped = new Map();
  for (const span of trace.spans) {
    counts[span.category]++;
    const key = JSON.stringify([span.category, span.service, span.operation]);
    const row = grouped.get(key) || {
      category: span.category, service: span.service, operation: span.operation, count: 0, totalMs: 0,
    };
    row.count++;
    row.totalMs += span.ms;
    grouped.set(key, row);
  }
  const rows = [...grouped.values()].sort((a, b) => b.totalMs - a.totalMs).map(row => ({
    ...row, totalMs: round(row.totalMs), averageMs: round(row.totalMs / row.count),
    percentOfRequest: trace.rootMs ? round(row.totalMs / trace.rootMs * 100) : null,
    decision: row.count > 5 ? 'Investigate batching or redundant spans' : 'Keep pending critical-path review',
  }));
  return { sample: trace.sample, requestMs: trace.rootMs, counts,
    note: 'Inclusive span durations overlap. Percentages can exceed 100%. Frequency alone does not establish N+1.',
    rows };
});
console.log(JSON.stringify(reports, null, 2));
