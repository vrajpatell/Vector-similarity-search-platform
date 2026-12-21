// Adapt only the hosted copy. Keep the full standalone console available in the jar.
import {readFileSync,writeFileSync} from 'node:fs';
function edit(file, replacements) {
  let s = readFileSync('public/'+file,'utf8');
  for (const [pattern,replacement] of replacements) {
    const next = s.replace(pattern,replacement);
    if (next===s) throw Error('Console source changed: '+pattern);
    s = next;
  }
  writeFileSync('public/'+file,s);
}
edit('index.html',[
  [/<p class="lede">[\s\S]*?<\/p>/,`<p class="lede">Search 1,500 synthetic products with a live Java 21 engine. Compare HNSW, IVF int8 and exact search on the same catalogue, or combine vector similarity with BM25 text ranking.</p>`],
  ['<a class="btn primary" href="#bench">Run a benchmark</a>','<a class="btn primary" href="#playground">Try a search</a>'],
  ['<a class="btn" href="#playground">Try a search</a>','<a class="btn" href="#bench">Run a benchmark</a>'],
  [/<div class="card-head"><h2>Load the demo catalogue[\s\S]*?<p id="demo-status".*?<\/p>/,`<div class="card-head"><h2>Explore the catalogue</h2></div>
  <p>Open the <a href="#playground">search playground</a> to find products similar to <code>p42</code>. For keyword search, choose <b>None (text only)</b> and enter <b>waterproof</b>. Combine the two to try hybrid search.</p>
  <p class="muted">This public demo is read-only. Each instance rebuilds three indexes over the same 64-dimensional vectors. To import your own data or test persistence, <a href="https://github.com/vrajpatell/Vector-similarity-search-platform#quick-start">run the engine locally</a>.</p>`],
  ['<tbody></tbody>','<tbody><tr><td colspan="6">Preparing the sample indexes…</td></tr></tbody>'],
  ['0.998 recall at 3.7× less memory.','Compare recall and estimated index memory in the lab.'],
  ['Quick · 20k×64','Quick · 1k×32'],['Standard · 100k×128','Standard · 5k×64'],
  ['Results stream in as each configuration finishes.','Results appear together after the run. Shared compute can affect timing.'],
  [/<select id="bench-history".*?<\/select>/,''],[/<button class="btn" type="button" id="bench-cancel".*?<\/button>/,''],
  ['max="6000"','max="2500"'],['max="32"','max="16"'],['name="ef_construction"','name="ef_construction" max="128"'],
  ['name="nprobe"','name="nprobe" max="128"']
]);
edit('app.js',[
  [/async function loadDemo[\s\S]*?(?=const pg =)/,''],
  ['$("#demo-form").addEventListener("submit", loadDemo);',''],
  [/const PRESETS = \{[\s\S]*?\n\};/,`const baseSpec = {n:1000,dims:32,queries:50,spread:1.5,threads:1,k:10,
    ef_search:[10,50,100], nprobes:[4,12], quantizations:["none","int8"],
    selectivities:[0.2], strategies:["auto","exact","filtered_traversal","two_hop"]};
const PRESETS = {
  quick:baseSpec, standard:{...baseSpec,n:5000,dims:64,queries:100},
  stress:{...baseSpec,n:3000,spread:2.5},
  filters:{...baseSpec,ef_search:[],nprobes:[],quantizations:[],selectivities:[0.5,0.1,0.02]}
};`],
  [/    const \{ jobs \} = await api\("GET", "\/_bench"\);[\s\S]*?(?=  \} catch)/,''],
  [/function fillHistory[\s\S]*?(?=function renderBench)/,`async function runBench(e) {
  e.preventDefault();
  const run = $("#bench-run");
  run.disabled = true;
  run.textContent = "Running…";
  try {
    const job = await api("POST", "/_bench", readBenchForm());
    bench.hiddenPareto.clear();
    bench.hiddenFilter.clear();
    bench.job = job;
    renderBench(job);
    toast(job.status === "done" ? "Benchmark finished in " + fmtDuration(job.elapsed_ms) : job.error, job.status !== "done");
  } catch (err) { toast(err.message, true); }
  finally { run.disabled = false; run.textContent = "Run benchmark"; }
}

`],
  ['$("#bench-cancel").disabled = !active;',''],
  [/  \$\("#bench-cancel"\).addEventListener[\s\S]*?(?=  \$\("#bench-copy-md"\))/,''],
  ['viz.graph = g;', 'viz.graph = g; viz.spec = body;'],
  ['"/_viz/hnsw/search", body','"/_viz/hnsw/search", {...body, graph:viz.spec}'],
  ['viz.pending = false;', 'viz.pending = false; if (!viz.graph) return;'],
  ['setInterval(pollHealth, 10000);','document.addEventListener("visibilitychange", () => { if (!document.hidden) pollHealth(); });'],
  ['await loadIndices().catch(() => {});','await loadIndices().catch(() => toast("Could not load indexes. Press Refresh to retry.",true));'],
  ['tabInit.overview = () => loadIndices().catch(() => {});','tabInit.overview = () => { if (!indices.length) loadIndices().catch(() => {}); };']
]);
