import assert from 'node:assert/strict';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {test} from 'node:test';
import {createQuota} from './quota.mjs';

const env = {UPSTASH_REDIS_REST_URL:'https://quota.invalid', UPSTASH_REDIS_REST_TOKEN:'test-only'};
const reply = result => Response.json({result});

test('two workers draw from one budget, and preview uses a separate key', async () => {
  const counts = new Map();
  async function send(url, options) {
    assert.equal(url, env.UPSTASH_REDIS_REST_URL);
    assert.equal(options.headers.Authorization, 'Bearer test-only');
    assert.equal(options.redirect, 'error');
    const [op, script, keys, key, ttl] = JSON.parse(options.body);
    assert.equal(op, 'EVAL');
    assert.equal(keys, '1');
    assert.match(script, /PEXPIRE/);
    assert.equal(ttl, '60000');
    counts.set(key, (counts.get(key) ?? 0) + 1);
    return reply([counts.get(key), 1100]);
  }
  const a = createQuota(env, send), b = createQuota(env, send);
  await Promise.all(Array.from({length:60}, (_, i) => (i % 2 ? a : b)('expensive')));
  await assert.rejects(a('expensive'), {status:429, retryAfter:'2'});
  await assert.rejects(b('expensive'), {status:429});
  await b('requests');
  await createQuota({...env, VERCEL_ENV:'preview'}, send)('expensive');
  await assert.rejects(createQuota(env, async () => reply([6001, 0]))('requests'),
    {status:429, retryAfter:'1'});
});

test('invalid configuration, outages and malformed replies fail closed', async () => {
  const unavailable = {status:503, retryAfter:'5', message:'Shared demo quota unavailable'};
  await assert.rejects(createQuota({})('requests'), unavailable);
  await assert.rejects(createQuota({...env, UPSTASH_REDIS_REST_URL:'http://invalid'},
    async () => reply([1, 10]))('requests'), unavailable);
  for (const send of [async () => { throw new Error('test-only'); },
    async () => new Response('', {status:401}), async () => reply([null, -1]),
    async () => reply([0, 100]), async () => Response.json({error:'test-only'})]) {
    await assert.rejects(createQuota(env, send)('expensive'), unavailable);
  }
});

test('adapter enforces both counters, including implicit graph rebuilds', async () => {
  const calls = [];
  const original = globalThis.fetch;
  try {
    Object.assign(process.env, env);
    globalThis.fetch = async (url, options) => {
      const key = JSON.parse(options.body)[3].split(':').at(-1);
      calls.push(key);
      return reply([key === 'expensive' ? 61 : 1, 9400]);
    };
    const {default:handler} = await import('../api/index.mjs');
    for (const [url, body] of [
      ['/_viz/hnsw/build', {n:100}], ['/_viz/hnsw/search', {graph:{n:200}}],
      ['/_bench', {n:500, dims:32, queries:2, clusters:2, nlist:2, pq_m:2,
        ef_search:[10], nprobes:[], selectivities:[], strategies:[], quantizations:[]}],
    ]) {
      const res = {setHeader(k,v){this[k]=v}, status(n){this.code=n;return this}, json(v){return v}};
      await handler({url, body, method:'POST', headers:{'content-type':'application/json'}}, res);
      assert.equal(res.code, 429);
      assert.equal(res['Retry-After'], '10');
      assert.deepEqual(calls.splice(0), ['requests', 'expensive']);
    }
  } finally {
    globalThis.fetch = original;
  }
});

// The CI service is a fresh, disposable container, never a project database.
test('Redis executes the quota script atomically and expires the counter',
  {skip: !process.env.QUOTA_TEST_CONTAINER}, async () => {
    const run = async (...args) => JSON.parse((await promisify(execFile)('docker',
      ['exec', process.env.QUOTA_TEST_CONTAINER, 'redis-cli', '--json', ...args])).stdout);
    const send = async (_, options) => reply(await run(...JSON.parse(options.body)));
    const workers = [createQuota(env, send), createQuota(env, send)];
    const key = 'vse:demo:production:expensive';
    await run('SET', key, '59', 'PX', '30000');
    const results = await Promise.allSettled(workers.map(w => w('expensive')));
    assert.equal(results.filter(r => r.status === 'fulfilled').length, 1);
    assert.equal(results.find(r => r.status === 'rejected').reason.status, 429);
    assert.ok(await run('PTTL', key) <= 30000);
    await run('PEXPIRE', key, '1');
    await new Promise(resolve => setTimeout(resolve, 50));
    await workers[0]('expensive');
    assert.equal(Number(await run('GET', key)), 1);
    assert.ok(await run('PTTL', key) > 0);
  });
