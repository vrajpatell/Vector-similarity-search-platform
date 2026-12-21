import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { setTimeout as delay } from 'node:timers/promises';
import { accessSync, constants, cpSync, chmodSync, mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { AsyncLocalStorage } from 'node:async_hooks';

import { createQuota } from '../deploy/quota.mjs';

const reserve = createQuota(process.env);
let worker, graphKey, graphQueue = Promise.resolve(), busy = false;
function start() {
  if (worker) return worker;
  const root = process.cwd() + '/runtime';
  let java = root + '/jre/bin/java';
  try { accessSync(java, constants.X_OK); } catch {
    const dest = mkdtempSync(tmpdir() + '/vse-');
    cpSync(root + '/jre', dest, { recursive: true });
    java = dest + '/bin/java';
    chmodSync(java, 0o755);
  }
  graphKey = null;
  const child = spawn(java, ['-Xmx320m','-XX:ActiveProcessorCount=2','-XX:+UseSerialGC',
    '-XX:TieredStopAtLevel=1','-cp', root + ':' + root + '/vse.jar','io.vse.server.DemoMain'],
    {stdio: ['pipe','pipe','inherit'], env:{LANG:'C.UTF-8',HOME:tmpdir()}});
  const ready = new Promise((resolve,reject) => {
    const timer = setTimeout(() => child.kill(), 20000);
    createInterface({input:child.stdout}).on('line', line => {
      if (/^READY [0-9]+$/.test(line)) {
        clearTimeout(timer);
        resolve('http://127.0.0.1:' + line.split(' ')[1]);
      }
    });
    function reset(e) {
      clearTimeout(timer);
      if (worker === ready) worker = null;
      reject(e);
    }
    child.once('error',reset);
    child.once('exit',code=>reset(new Error('Java exited: '+code)));
  });
  worker = ready;
  return ready;
}

function check(ok, message='Invalid demo parameters') {
  if (!ok) throw Object.assign(new Error(message), {status:400});
}
function limits(obj,fields) {
  for (const [key,max] of Object.entries(fields)) {
    const n = obj?.[key];
    if (n !== undefined) check(Number.isSafeInteger(n) && n > 0 && n <= max, key+' must be between 1 and '+max);
  }
}
// The visitor's address as Vercel's edge reports it. The engine rate-limits per visitor with it;
// only this adapter can reach the engine's loopback port, so the header cannot be spoofed there.
const request = new AsyncLocalStorage();
function clientAddress(req) {
  const real = req.headers['x-real-ip'];
  const fwd = req.headers['x-forwarded-for'];
  const ip = (typeof real === 'string' && real) || (typeof fwd === 'string' && fwd.split(',')[0].trim());
  return ip && /^[0-9a-fA-F:.]{2,45}$/.test(ip) ? ip : undefined;
}
async function call(path,body) {
  const visitor = request.getStore()?.visitor;
  const headers = {...(visitor ? {'x-forwarded-for':visitor} : {}),
    ...(body===undefined ? {} : {'content-type':'application/json'})};
  const r = await fetch((await start())+path, {
    method: body===undefined ? 'GET':'POST', signal:AbortSignal.timeout(18000), headers,
    ...(body===undefined?{}:{body:JSON.stringify(body)})
  });
  const text = (r.headers.get('content-type') ?? '').startsWith('text/plain');
  const data = text ? await r.text() : await r.json();
  if (!r.ok) {
    throw Object.assign(new Error(data.error?.reason || 'Engine error'),
      {status:r.status, retryAfter:r.headers.get('retry-after')});
  }
  return data;
}

// Replay the browser's seeded graph after cold starts or concurrent visitors.
async function graph(path,b) {
  const {n=1500,m=6,ef_construction=48,clusters=9} = b.graph ?? b;
  const spec = {n,m,ef_construction,clusters};
  limits(spec,{n:2000,m:16,ef_construction:128,clusters:64});
  limits(b,{ef:500,k:50});
  const key = JSON.stringify(spec);
  const result = graphQueue.then(async()=>{
    const build = path.endsWith('/build');
    if (build || graphKey!==key) {
      await reserve('expensive');
      const g = await call('/_viz/hnsw/build',spec);
      graphKey = key;
      if (build) return g;
    }
    return call('/_viz/hnsw/search',b);
  });
  graphQueue = result.catch(()=>{});
  return result;
}

const caps = {max_n:5000,max_dims:64,max_values:320000,max_queries:120};
async function benchmark(b) {
  if (busy) throw Object.assign(new Error('Benchmark in progress. Try again shortly.'),{status:409});
  limits(b,{n:caps.max_n,dims:64,queries:120,clusters:64,threads:2,k:50,hnsw_m:24,
    hnsw_ef_construction:160,nlist:160,pq_m:16});
  check(b.n && b.dims && b.queries && b.clusters && b.nlist && b.pq_m);
  for (const key of ['ef_search','nprobes','selectivities','strategies','quantizations']) {
    check(Array.isArray(b[key]) && b[key].length<=5);
  }
  check([...b.ef_search,...b.nprobes].every(n=>Number.isSafeInteger(n)&&n>=1&&n<=250));
  check(b.ef_search.length+b.nprobes.length*b.quantizations.length+
    b.selectivities.length*b.strategies.length<=18,'Choose at most 18 benchmark configurations');
  busy=true;
  try {
    await reserve('expensive');
    let job = await call('/_bench',{...b,oversample:4,filter_ef:80});
    const end = Date.now()+32000;
    while (['queued','running'].includes(job.status) || !job.rows) {
      if (Date.now()>end) throw Object.assign(new Error('Try a smaller benchmark'),{status:408});
      await delay(300);
      job = await call('/_bench/'+job.id);
    }
    return job;
  } finally { busy=false; }
}

const read = /^\/(?:_health(?:\/(?:live|ready))?|_metrics|_stats|_cat\/indices|_bench\/_defaults|demo-(?:products|flat|ivf)(?:\/(?:_stats|_count|_doc\/p\d{1,4}))?)$/;
const search = /^\/demo-(?:products|flat|ivf)\/_search$/;
export default function handler(req,res) {
  return request.run({visitor:clientAddress(req)}, () => handle(req,res));
}

async function handle(req,res) {
  res.setHeader('Cache-Control','no-store');
  try {
    const url = new URL(req.url,'https://demo.local');
    const route = url.searchParams.get('path');
    const path = route ? '/'+route.replace(/^\//,'') : url.pathname;
    if (req.method==='GET' && read.test(path)) {
      if (!path.startsWith('/_health')) await reserve('requests');
      const data = await call(path);
      if (typeof data === 'string') {
        res.setHeader('Content-Type','text/plain; version=0.0.4; charset=utf-8');
        return res.status(200).send(data);
      }
      if (path==='/_bench/_defaults') Object.assign(data.limits,caps);
      return res.json(data);
    }
    if (req.method!=='POST' || !(search.test(path) || ['/_bench','/_viz/hnsw/build','/_viz/hnsw/search'].includes(path))) {
      return res.status(404).json({error:{reason:'Route unavailable in this read-only demo'}});
    }
    check(req.headers['content-type']?.split(';')[0]==='application/json','Send JSON');
    const body = req.body;
    check(body && typeof body==='object' && !Array.isArray(body) && JSON.stringify(body).length<=16384);
    await reserve('requests');
    if (path==='/_bench') return res.json(await benchmark(body));
    if (path.startsWith('/_viz/')) return res.json(await graph(path,body));
    limits(body,{size:100});
    limits(body.knn,{k:100,num_candidates:10000,nprobe:128,oversample:10});
    for (const fusion of [body.rank?.rrf,body.rank?.linear]) {
      limits(fusion,{rank_window_size:500,window_size:500,rank_constant:1000});
    }
    return res.json(await call(path,body));
  } catch (e) {
    if (!e.status || e.status>=500) console.error('Demo error:',e.message);
    if (e.retryAfter) res.setHeader('Retry-After', e.retryAfter);
    return res.status(e.status || 503).json({error:{reason:e.status<500?e.message:'Search worker unavailable. Retry shortly.'}});
  }
}
