import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const repo = fileURLToPath(new URL('../', import.meta.url)).replace(/[\\/]$/, '');
const revision = process.argv[2] || 'HEAD';
const git = (...args) => execFileSync('git', ['-c', `safe.directory=${repo.replaceAll('\\', '/')}`, ...args], {
  cwd: repo, encoding: 'utf8',
});
const controllers = git('ls-tree', '-r', '--name-only', revision).split(/\r?\n/).filter(
  path => /\/src\/main\/java\/.*\/controller\/.*Controller(?:V\d+)?\.java$/.test(path)
    && !path.startsWith('am-oms/'),
);
const inventory = [];
for (const file of controllers) {
  const source = git('show', `${revision}:${file}`);
  if (!/^@RestController\s*$/m.test(source)) continue;
  const base = source.match(/^@RequestMapping\("\/[^"]*"\)/m)?.[0].split('"')[1];
  if (!base) throw new Error(`Missing controller base path for ${file}`);
  const fields = [...source.matchAll(/private final \w+ (\w+);/g)].map(match => match[1]);
  const mappings = [...source.matchAll(/^\s+@(Get|Post|Put|Patch|Delete)Mapping\b([^\n]*)/gm)];
  for (const [index, mapping] of mappings.entries()) {
    const block = source.slice(mapping.index + mapping[0].length, mappings[index + 1]?.index);
    const signature = block.match(/^\s*public\s+[^\n]+?\s+(\w+)\s*\(/m);
    if (!signature) throw new Error(`Missing handler for ${file} ${mapping[0]}`);
    const calls = [...new Set([...block.matchAll(/\b(\w+)\s*\.\s*(\w+)\s*\(/g)]
      .filter(match => fields.includes(match[1])).map(match => `${match[1]}.${match[2]}`))];
    const media = mapping[2].match(/consumes\s*=\s*MediaType\.(\w+)/)?.[1];
    if (media && !['APPLICATION_JSON_VALUE', 'MULTIPART_FORM_DATA_VALUE'].includes(media)) {
      throw new Error(`Unmapped media type ${media}`);
    }
    inventory.push({
      method: mapping[1].toUpperCase(),
      path: base + (mapping[2].match(/"([^"]*)"/)?.[1] || ''),
      media: media === 'MULTIPART_FORM_DATA_VALUE' ? 'multipart/form-data' : media ? 'application/json' : null,
      handler: signature[1], file,
      line: source.slice(0, mapping.index + mapping[0].length).split('\n').length,
      calls,
    });
  }
}
for (const path of ['/actuator/health', '/actuator/health/{component}', '/actuator/info',
  '/actuator/metrics', '/actuator/metrics/{requiredMetricName}', '/actuator/prometheus',
  '/v3/api-docs', '/v3/api-docs.yaml', '/v3/api-docs/swagger-config',
  '/swagger-ui.html', '/swagger-ui/{asset}']) {
  inventory.push({ method: 'GET', path, media: null, handler: 'Spring framework',
    file: 'am-trade-app/src/main/resources/application.yml', line: 97, calls: [] });
}
console.log(JSON.stringify(inventory, null, 2));
