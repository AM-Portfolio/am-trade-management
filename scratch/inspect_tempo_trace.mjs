// Writes operation names and timing only. Raw span attributes stay in memory.
const base = new URL(process.env.GRAFANA_URL);
const uid = process.env.TEMPO_DATASOURCE_UID || 'tempo';
const traceIds = process.argv.slice(2);
if (base.protocol !== 'https:' || !traceIds.length || traceIds.some(id => !/^[a-f0-9]{32}$/i.test(id))) {
  throw new Error('Set GRAFANA_URL and pass one or more 32-character Tempo trace IDs');
}
const headers = process.env.GRAFANA_TOKEN
  ? { Authorization: `Bearer ${process.env.GRAFANA_TOKEN}` }
  : { Authorization: `Basic ${Buffer.from(`${process.env.GRAFANA_USER}:${process.env.GRAFANA_PASSWORD}`).toString('base64')}` };
const normalized = [];
for (const [index, id] of traceIds.entries()) {
  const uri = new URL(`/api/datasources/proxy/uid/${encodeURIComponent(uid)}/api/traces/${id}`, base);
  const response = await fetch(uri, { headers, redirect: 'error', signal: AbortSignal.timeout(20000) });
  if (!response.ok) throw new Error(`Tempo trace ${index + 1} returned HTTP ${response.status}`);
  const json = await response.json();
  const batches = json.batches ?? json.resourceSpans;
  if (!Array.isArray(batches)) throw new Error('Unexpected Tempo trace format');
  const spans = batches.flatMap(batch => {
    const name = batch.resource?.attributes?.find(attr => attr.key === 'service.name')?.value?.stringValue;
    return (batch.scopeSpans ?? batch.instrumentationLibrarySpans ?? []).flatMap(scope => scope.spans.map(span => {
      const keys = (span.attributes ?? []).map(attr => attr.key);
      const operation = span.name
        .replace(/https?:\/\/\S+|\?\S+/g, '[redacted]')
        .replace(/\/[^/\s{}]*[0-9][^/\s{}]*/g, segment => /^\/v\d+$/.test(segment) ? segment : '/{value}')
        .replace(/[^\s/]+@[^\s/]+/g, '[redacted]');
      return { service: name, operation, id: span.spanId, parent: span.parentSpanId,
        kind: span.kind, keys, startNs: span.startTimeUnixNano, endNs: span.endTimeUnixNano };
    }));
  });
  if (!spans.length) throw new Error(`Trace ${index + 1} contains no spans`);
  normalized.push({ sample: index + 1, spans });
}
console.log(JSON.stringify(normalized, null, 2));
