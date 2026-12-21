import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { setTimeout as delay } from 'node:timers/promises';
import { accessSync, constants, cpSync, chmodSync, mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';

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
async function call(path,body) {
  const r = await fetch((await start())+path, {
    method: body===undefined ? 'GET':'POST', signal:AbortSignal.timeout(18000),
    ...(body===undefined?{}:{headers:{'content-type':'application/json'},body:JSON.stringify(body)})
  });
  const data = await r.json();
  if (!r.ok) throw Object.assign(new Error(data.error?.reason || 'Engine error'),{status:r.status});
  return data;
}

// Replay the browser's seeded graph after cold starts or concurrent visitors.
async function graph(path,b) {
  const {n=1500,m=6,ef_construction=48,clusters=9} = b.graph ?? b;
  const spec = {n,m,ef_construction,clusters};
  limits(spec,{n:2500,m:16,ef_construction:128,clusters:64});
  limits(b,{ef:500,k:50});
  const key = JSON.stringify(spec);
  const result = graphQueue.then(async()=>{
    const build = path.endsWith('/build');
    if (build || graphKey!==key) {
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

const read = /^\/(?:_health|_stats|_cat\/indices|_bench\/_defaults|demo-(?:products|flat|ivf)(?:\/(?:_stats|_count|_doc\/p\d{1,4}))?)$/;
const search = /^\/demo-(?:products|flat|ivf)\/_search$/;
export default async function handler(req,res) {
  res.setHeader('Cache-Control','no-store');
  try {
    const url = new URL(req.url,'https://demo.local');
    const route = url.searchParams.get('path');
    const path = route ? '/'+route.replace(/^\//,'') : url.pathname;
    if (req.method==='GET' && read.test(path)) {
      const data = await call(path);
      if (path==='/_bench/_defaults') Object.assign(data.limits,caps);
      return res.json(data);
    }
    if (req.method!=='POST' || !(search.test(path) || ['/_bench','/_viz/hnsw/build','/_viz/hnsw/search'].includes(path))) {
      return res.status(404).json({error:{reason:'Route unavailable in this read-only demo'}});
    }
    check(req.headers['content-type']?.split(';')[0]==='application/json','Send JSON');
    const body = req.body;
    check(body && typeof body==='object' && !Array.isArray(body) && JSON.stringify(body).length<=16384);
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
    return res.status(e.status || 503).json({error:{reason:e.status<500?e.message:'Search worker unavailable. Retry shortly.'}});
  }
}
