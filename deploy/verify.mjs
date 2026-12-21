// Post-deployment check, run by .github/workflows/deploy-demo.yml against a deployment's own URL
// before it is promoted, and again against the public domain afterwards.
//   node deploy/verify.mjs https://<deployment> 0.2.0-SNAPSHOT
// VERCEL_AUTOMATION_BYPASS_SECRET (optional) passes Vercel deployment protection. It is sent as a
// header and never printed.
import assert from 'node:assert/strict';

const [base, expectedVersion] = process.argv.slice(2);
assert.ok(base?.startsWith('https://') || base?.startsWith('http://'), 'usage: verify.mjs <url> <version>');
const bypass = process.env.VERCEL_AUTOMATION_BYPASS_SECRET;
const headers = bypass ? {'x-vercel-protection-bypass': bypass} : {};

async function get(path, expect = 200) {
  for (let attempt = 1; ; attempt++) {
    const r = await fetch(new URL(path, base), {headers, signal: AbortSignal.timeout(30000)});
    // A cold start builds three indexes; give it a few tries before failing.
    if (r.status >= 500 && attempt < 5) { await new Promise(s => setTimeout(s, 3000 * attempt)); continue; }
    assert.equal(r.status, expect, `GET ${path}`);
    return r;
  }
}
async function post(path, body, expect = 200) {
  const r = await fetch(new URL(path, base), {method: 'POST', signal: AbortSignal.timeout(30000),
    headers: {...headers, 'content-type': 'application/json'}, body: JSON.stringify(body)});
  assert.equal(r.status, expect, `POST ${path}`);
  return r.json();
}

const health = await (await get('/_health')).json();
assert.equal(health.status, 'green', 'health is ' + health.status);
assert.equal((await (await get('/_health/ready')).json()).status, 'ready');
await get('/_health/live');

const metrics = await (await get('/_metrics')).text();
const version = metrics.match(/^vse_build_info\{version="([^"]+)"\} 1$/m)?.[1];
assert.equal(version, expectedVersion, 'deployed version');

const cat = await (await get('/_cat/indices')).json();
assert.deepEqual(cat.map(c => c.index).sort(), ['demo-flat', 'demo-ivf', 'demo-products']);
assert.ok(cat.every(c => c['docs.count'] === 1500), 'each index has 1,500 documents');
const doc = await (await get('/demo-products/_doc/p42')).json();
for (const {index} of cat) {
  const r = await post(`/${index}/_search`, {knn: {query_vector: doc._source.vector, k: 3}});
  assert.equal(r.hits.hits[0]._id, 'p42', `${index} self-match`);
}
// Writes and administration stay unavailable.
const write = await fetch(new URL('/demo-products/_doc/x', base), {method: 'PUT', headers});
assert.equal(write.status, 404, 'writes are not routed');
console.log(`verified ${new URL(base).host}: version ${version}, ${cat.length} indexes, read-only`);
