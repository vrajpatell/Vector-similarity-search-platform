import assert from 'node:assert/strict';
// Build-time requests use a local stub. Never consume a deployment's quota or use its token.
const realFetch = globalThis.fetch;
process.env.UPSTASH_REDIS_REST_URL = 'https://quota.invalid';
process.env.UPSTASH_REDIS_REST_TOKEN = 'stub';
globalThis.fetch = async (url, options) => url === 'https://quota.invalid'
  ? Response.json({result:[1, 60000]}) : realFetch(url, options);
const {default:handler} = await import('../api/index.mjs');
async function request(url,body,expected=200,method=body?'POST':'GET'){
  const req={url,method,body,headers:{'content-type':'application/json'}};
  const res={setHeader(){},status(n){this.code=n;return this},json(x){return x},send(x){return x}};
  const data=await handler(req,res);
  assert.equal(res.code??200,expected,url+' '+JSON.stringify(data).slice(0,250));
  return data;
}
try {
  for(const probe of ['/_health','/_health/live','/_health/ready']) await request(probe);
  const metrics=await request('/_metrics');
  assert.match(metrics,/^vse_build_info\{version="[^"]+"\} 1$/m);
  assert.match(metrics,/^vse_index_docs\{index="demo-products"\} 1500$/m);
  const cat=await request('/_cat/indices');
  assert.equal(cat.length,3);
  const stats=await request('/_stats');
  assert.ok(cat.every(c=>stats.indices[c.index].vectors.hot_bytes>0 && c['docs.count']===1500));
  const doc=await request('/demo-products/_doc/p42');
  const knn={query_vector:doc._source.vector,k:10,num_candidates:100};
  for(const {index} of cat){
    const r=await request('/'+index+'/_search',{knn,profile:true});
    assert.equal(r.hits.hits[0]._id,'p42');
    console.log('Self-match',index,r.profile.knn_strategy);
  }
  const filter={term:{category:'shoes'}},query={match:{text:'waterproof'}};
  for(const body of [{query},{knn,query,rank:{rrf:{rank_constant:60}}}]){
    const r=await request('/demo-products/_search',{...body,filter,profile:true});
    assert.ok(r.hits.hits.length&&r.hits.hits.every(h=>h._source.category==='shoes'));
    console.log('Filtered search',r.hits.hits.length,r.profile.fusion);
  }
  const graph={n:100,m:5,clusters:8};
  const a=await request('/_viz/hnsw/build',graph);
  const q={graph,x:0.3,y:0.5};
  const first=await request('/_viz/hnsw/search',q);
  await request('/_viz/hnsw/build',{n:120});
  assert.deepEqual(await request('/_viz/hnsw/search',q),first);
  assert.deepEqual((await request('/_viz/hnsw/build',graph)).edges,a.edges);
  await request('/_demo/products',{},404);
  await request('/demo-products',undefined,404,'DELETE');
  await request('/demo-products/_search',{size:101},400);
  const job=await request('/_bench',{n:1000,dims:32,queries:50,threads:1,clusters:10,nlist:62,pq_m:8,
   ef_search:[10,50,100],nprobes:[4,12],quantizations:['none','int8'],selectivities:[0.2],
   strategies:['auto','exact','filtered_traversal','two_hop']});
  assert.equal(job.status,'done',job.error);
  assert.equal(job.rows.length,12);
  console.log('Demo checks passed',JSON.stringify(job.rows.map(r=>[r.series,r.knob_value,r.recall,Math.round(r.qps),r.p99_ms,r.scored_per_query,r.hot_mb])));
  process.exit(0);
} catch(e){ console.error(e); process.exit(1); }
