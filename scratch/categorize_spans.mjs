import { readFileSync } from 'node:fs';

export function category(span, rootId, rootService) {
  const name = span.operation.toLowerCase();
  if (span.id === rootId) return 'HTTP/controller';
  if (/security|authoriz|authenticat|filterchain|middleware|rate.?limit/.test(name)) return 'Security/middleware';
  if (/redis|lettuce|cache|getex|mget|setex/.test(name) || /^h?m?get(all)?$/.test(name)) return 'Cache';
  if (span.keys.some(key => key.startsWith('db.')) || /mongo|^find$|sql|jdbc/.test(name)) return 'Database';
  if (/feature.?flag|calendar.?status|config|metadata|active.?provider/.test(name)) return 'Config/metadata';
  if (span.service !== rootService || ((span.kind === 'SPAN_KIND_CLIENT' || span.kind === 3)
       && span.keys.some(key => /^(http\.|url\.|server.address)/.test(key)))) return 'External provider/downstream';
  if (/^(http |get \/|post \/|put \/|delete \/|patch \/)/.test(name)) return 'HTTP/controller';
  return 'Service/orchestration';
}

const traces = JSON.parse(readFileSync(process.argv[2], 'utf8'));
const rootService = process.env.TRACE_ROOT_SERVICE || 'am-trade-management';
for (const trace of traces) {
  const index = new Map(trace.spans.map(span => [span.id, span]));
  const roots = trace.spans.filter(span => span.service === rootService &&
    (span.kind === 'SPAN_KIND_SERVER' || span.kind === 2) && index.get(span.parent)?.service !== rootService);
  if (roots.length !== 1) throw new Error(`Sample ${trace.sample} has ${roots.length} candidate service request roots`);
  const root = roots[0];
  trace.rootMs = Number(BigInt(root.endNs) - BigInt(root.startNs)) / 1e6;
  for (const span of trace.spans) {
    span.category = category(span, root.id, rootService);
    span.ms = Number(BigInt(span.endNs) - BigInt(span.startNs)) / 1e6;
  }
}
console.log(JSON.stringify(traces, null, 2));
