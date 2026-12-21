/* vse console: overview, search playground, benchmark lab and HNSW explorer.
   Plain browser JavaScript, no build step; talks to the same server that serves it. */
"use strict";

const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));
const { esc, fmtCompact, cssVar } = Charts;

/* ------------------------------------------------------------------ helpers */

class ApiError extends Error {
  constructor(status, body) {
    const reason = body?.error?.reason || body?.error?.type || `HTTP ${status}`;
    super(reason);
    this.status = status;
    this.body = body;
  }
}

/* The API key lives in sessionStorage only: never in the URL, never in localStorage. */
const KEY_SLOT = "vse.apiKey";

async function api(method, path, body, retried = false) {
  const init = { method, headers: {} };
  if (body !== undefined) {
    init.headers["Content-Type"] = "application/json";
    init.body = typeof body === "string" ? body : JSON.stringify(body);
  }
  const key = sessionStorage.getItem(KEY_SLOT);
  if (key) init.headers["Authorization"] = `Bearer ${key}`;
  const res = await fetch(path, init);
  const text = await res.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = text; }
  if (res.status === 401 && !retried) {
    if (key) sessionStorage.removeItem(KEY_SLOT);
    const entered = window.prompt("This server requires an API key (sent as a Bearer token and kept for this tab only):");
    if (entered && entered.trim()) {
      sessionStorage.setItem(KEY_SLOT, entered.trim());
      return api(method, path, body, true);
    }
  }
  if (!res.ok) throw new ApiError(res.status, data);
  return data;
}

let toastTimer;
function toast(msg, isError = false) {
  const t = $("#toast");
  t.textContent = msg;
  t.className = "toast" + (isError ? " error" : "");
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (t.hidden = true), isError ? 6000 : 2600);
}

const fmtInt = (v) => (v == null ? "–" : Math.round(v).toLocaleString());
const fmtMs = (v) => (v == null ? "–" : v < 1 ? v.toFixed(3) : v < 10 ? v.toFixed(2) : v.toFixed(1));
const fmtRecall = (v) => (v == null ? "–" : v.toFixed(3));
const fmtPct = (v) => {
  const p = v * 100;
  return (p >= 10 ? p.toFixed(0) : p >= 1 ? +p.toFixed(1) : +p.toFixed(2)) + "%";
};
const fmtMb = (v) => (v >= 100 ? v.toFixed(0) : v >= 10 ? v.toFixed(1) : v.toFixed(2));
const fmtDuration = (ms) => {
  const s = ms / 1000;
  return s < 60 ? `${s.toFixed(1)} s` : `${Math.floor(s / 60)} min ${Math.round(s % 60)} s`;
};

function stat(label, value, note = "") {
  return `<div class="stat"><div class="stat-label">${esc(label)}</div>` +
    `<div class="stat-value">${esc(value)}</div>` +
    (note ? `<div class="stat-note">${esc(note)}</div>` : "") + `</div>`;
}

async function copyText(text, what) {
  try {
    await navigator.clipboard.writeText(text);
    toast(`${what} copied to the clipboard`);
  } catch {
    toast("Clipboard is unavailable here", true);
  }
}

function gaussian() {
  let u = 0, v = 0;
  while (u === 0) u = Math.random();
  while (v === 0) v = Math.random();
  return Math.sqrt(-2 * Math.log(u)) * Math.cos(2 * Math.PI * v);
}

function debounce(fn, ms) {
  let t;
  return (...a) => { clearTimeout(t); t = setTimeout(() => fn(...a), ms); };
}

/* ------------------------------------------------------------------ shell: tabs, theme, health */

const TABS = ["overview", "playground", "bench", "explorer"];
const tabInit = {};

function showTab() {
  const name = TABS.includes(location.hash.slice(1)) ? location.hash.slice(1) : "overview";
  for (const t of TABS) $(`#tab-${t}`).hidden = t !== name;
  for (const a of $$(".tabs a")) a.setAttribute("aria-selected", String(a.dataset.tab === name));
  Charts.hideTip();
  if (tabInit[name]) tabInit[name]();
  window.dispatchEvent(new Event("vse:tab"));
}

function effectiveTheme() {
  const set = document.documentElement.dataset.theme;
  if (set) return set;
  return matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
}

function applyTheme(theme) {
  if (theme) document.documentElement.dataset.theme = theme;
  else delete document.documentElement.dataset.theme;
  window.dispatchEvent(new Event("vse:theme"));
}

async function pollHealth() {
  const pill = $("#health");
  try {
    const h = await api("GET", "/_health");
    pill.className = "pill ok";
    pill.lastElementChild.textContent = `${h.status} · ${h.number_of_indices} ${h.number_of_indices === 1 ? "index" : "indices"}`;
  } catch {
    pill.className = "pill down";
    pill.lastElementChild.textContent = "server unreachable";
  }
}

/* ------------------------------------------------------------------ overview */

let indices = []; // [{index, type, dims, docs, hotBytes, metaBytes}]
let nodeMemory = null; // /_stats "node.memory", absent on servers older than v0.2
let serverLimits = null;

async function loadIndices() {
  const [cat, stats] = await Promise.all([api("GET", "/_cat/indices"), api("GET", "/_stats")]);
  nodeMemory = stats.node?.memory ?? null;
  indices = cat.map((c) => ({
    index: c.index, type: c.type, dims: c.dims, docs: c["docs.count"],
    hotBytes: stats.indices?.[c.index]?.vectors?.hot_bytes ?? 0,
    metaBytes: stats.indices?.[c.index]?.metadata?.estimated_bytes ?? 0,
    description: stats.indices?.[c.index]?.vectors?.index ?? "",
  })).sort((a, b) => a.index.localeCompare(b.index));
  renderIndices();
  fillIndexSelect();
  return indices;
}

function renderIndices() {
  const body = $("#indices-table tbody");
  if (!indices.length) {
    body.innerHTML = `<tr><td colspan="7" class="muted">No indices yet. Load the demo catalogue to create one.</td></tr>`;
  } else {
    body.innerHTML = indices.map((i) =>
      `<tr><td>${esc(i.index)}</td><td title="${esc(i.description)}">${esc(i.type)}</td><td class="num">${fmtInt(i.dims)}</td>` +
      `<td class="num">${fmtInt(i.docs)}</td><td class="num">${fmtMb(i.hotBytes / 1048576)}</td>` +
      `<td class="num">${fmtMb(i.metaBytes / 1048576)}</td>` +
      `<td class="num"><a href="#playground" data-search="${esc(i.index)}">Search</a></td></tr>`).join("");
  }
  const docs = indices.reduce((s, i) => s + i.docs, 0);
  const mb = indices.reduce((s, i) => s + i.hotBytes, 0) / 1048576;
  const metaMb = indices.reduce((s, i) => s + i.metaBytes, 0) / 1048576;
  const heap = nodeMemory ? `JVM heap ${fmtMb(nodeMemory.heap_used_bytes / 1048576)} of ${fmtMb(nodeMemory.heap_max_bytes / 1048576)} MB` : "active vector index data";
  $("#overview-stats").innerHTML =
    stat("Indices", fmtInt(indices.length), indices.map((i) => i.index).slice(0, 3).join(", ") || "none yet") +
    stat("Documents", fmtCompact(docs), serverLimits ? `across all indices · ${serverLimits.cores} CPU cores` : "across all indices") +
    stat("Vector working set", `${fmtMb(mb)} MB`, `estimated · ${heap}`) +
    stat("Metadata memory", `${fmtMb(metaMb)} MB`, "filter postings, estimated");
}

async function loadDemo(e) {
  e.preventDefault();
  const f = new FormData(e.target);
  const body = { n: +f.get("n"), dims: +f.get("dims"), type: f.get("type") };
  if (indices.some((i) => i.index === "demo-products")) {
    if (!window.confirm("Replace the existing demo-products index? It stays searchable until the new one is ready.")) return;
    body.replace = true;
  }
  const status = $("#demo-status");
  const btn = e.target.querySelector("button");
  btn.disabled = true;
  status.textContent = `Generating and indexing ${fmtInt(body.n)} products…`;
  try {
    const r = await api("POST", "/_demo/products", body);
    status.textContent = `Loaded ${fmtInt(r.docs)} documents into ${r.index} (${r.type}, ${r.dims} dims) in ${r.seconds.toFixed(1)} s. Try the search playground.`;
    await loadIndices();
    $("#pg-index").value = r.index;
    pgIndexChanged();
    pollHealth();
  } catch (err) {
    status.textContent = `Failed: ${err.message}`;
  } finally {
    btn.disabled = false;
  }
}

/* ------------------------------------------------------------------ playground */

const pg = { vector: null, lastBody: null, fields: new Set(), docCache: new Map() };

function fillIndexSelect() {
  const sel = $("#pg-index");
  const prev = sel.value;
  sel.innerHTML = indices.length
    ? indices.map((i) => `<option value="${esc(i.index)}">${esc(i.index)} (${fmtCompact(i.docs)} docs)</option>`).join("")
    : `<option value="">no indices</option>`;
  if (indices.some((i) => i.index === prev)) sel.value = prev;
  else if (indices.some((i) => i.index === "demo-products")) sel.value = "demo-products";
}

const currentIndex = () => indices.find((i) => i.index === $("#pg-index").value);

async function fetchDoc(index, id) {
  const key = index + "\u0000" + id;
  if (!pg.docCache.has(key)) pg.docCache.set(key, await api("GET", `/${encodeURIComponent(index)}/_doc/${encodeURIComponent(id)}`));
  return pg.docCache.get(key);
}

function rememberFields(source) {
  for (const k of Object.keys(source || {})) if (k !== "vector" && k !== "text") pg.fields.add(k);
  $("#pg-fields").innerHTML = [...pg.fields].map((f) => `<option value="${esc(f)}">`).join("");
}

function sourceTags(source, limit = 8) {
  return Object.entries(source || {})
    .filter(([k]) => k !== "vector" && k !== "text")
    .slice(0, limit)
    .map(([k, v]) => `<span class="tag">${esc(k)} <b>${esc(typeof v === "number" && !Number.isInteger(v) ? v.toFixed(2) : v)}</b></span>`)
    .join("");
}

async function previewDoc() {
  const idx = currentIndex();
  const id = $("#pg-doc").value.trim();
  const out = $("#pg-doc-preview");
  if (!idx || !id) { out.textContent = ""; return; }
  try {
    const d = await fetchDoc(idx.index, id);
    rememberFields(d._source);
    out.innerHTML = `<b>${esc(d._source.text || d._id)}</b><br>${sourceTags(d._source, 6)}`;
  } catch (err) {
    out.textContent = err.status === 404 ? `No document "${id}" in ${idx.index}.` : err.message;
  }
}

/** A random existing document: the nearest neighbour of a random direction. Works for any index. */
async function randomDoc() {
  const idx = currentIndex();
  if (!idx) return;
  const v = Array.from({ length: idx.dims }, gaussian);
  const r = await api("POST", `/${encodeURIComponent(idx.index)}/_search`,
    { knn: { field: "vector", query_vector: v, k: 1, num_candidates: 20 }, size: 1 });
  const hit = r.hits.hits[0];
  if (hit) {
    $("#pg-doc").value = hit._id;
    await previewDoc();
  }
}

async function pgIndexChanged() {
  pg.fields.clear();
  $("#pg-doc").value = "";
  $("#pg-doc-preview").textContent = "";
  if (!currentIndex()) return;
  if (currentIndex().index === "demo-products") {
    $("#pg-doc").value = "p42";
    await previewDoc();
  } else {
    await randomDoc().catch(() => {});
  }
}

function addFilterRow(field = "", op = "term", value = "") {
  const row = document.createElement("div");
  row.className = "filter-row";
  row.innerHTML =
    `<input class="f-field" list="pg-fields" placeholder="field" value="${esc(field)}" aria-label="Filter field">` +
    `<select class="f-op" aria-label="Filter operator">` +
    ["term", "gte", "lte", "exists"].map((o) => `<option${o === op ? " selected" : ""}>${o}</option>`).join("") +
    `</select><input class="f-value" placeholder="value" value="${esc(value)}" aria-label="Filter value">` +
    `<button type="button" title="Remove filter" aria-label="Remove filter">×</button>`;
  row.querySelector("button").addEventListener("click", () => row.remove());
  $("#pg-filters").appendChild(row);
}

function parseScalar(v) {
  if (v === "true") return true;
  if (v === "false") return false;
  if (v !== "" && !isNaN(+v)) return +v;
  return v;
}

function buildFilter() {
  const must = [];
  const ranges = {};
  for (const row of $$("#pg-filters .filter-row")) {
    const field = row.querySelector(".f-field").value.trim();
    const op = row.querySelector(".f-op").value;
    const raw = row.querySelector(".f-value").value.trim();
    if (!field) continue;
    if (op === "exists") must.push({ exists: { field } });
    else if (op === "term") {
      if (raw === "") continue;
      must.push({ term: { [field]: parseScalar(raw) } });
    } else {
      if (raw === "" || isNaN(+raw)) continue;
      (ranges[field] ||= {})[op] = +raw;
    }
  }
  for (const [field, r] of Object.entries(ranges)) must.push({ range: { [field]: r } });
  return must.length ? { bool: { must } } : null;
}

async function queryVector() {
  const idx = currentIndex();
  const source = new FormData($("#search-form")).get("vsource");
  if (source === "none") return null;
  if (source === "random") return Array.from({ length: idx.dims }, gaussian);
  const id = $("#pg-doc").value.trim();
  if (!id) throw new Error("Enter a document id, or pick a random one.");
  const d = await fetchDoc(idx.index, id);
  if (!d._source.vector) throw new Error(`Document "${id}" has no vector.`);
  return d._source.vector;
}

function buildBody(vector, overrides = {}) {
  const f = new FormData($("#search-form"));
  const k = Math.max(1, +f.get("k") || 10);
  const text = (f.get("text") || "").trim();
  const filter = buildFilter();
  const body = { size: k };
  if (vector) {
    body.knn = { field: "vector", query_vector: vector, k, num_candidates: Math.max(k, +f.get("nc") || 100) };
    const strategy = overrides.strategy ?? f.get("strategy");
    if (strategy && strategy !== "auto") body.knn.filter_strategy = strategy;
    if (f.get("nprobe")) body.knn.nprobe = +f.get("nprobe");
  }
  if (text && !overrides.vectorOnly) body.query = { match: { text } };
  if (filter) body.filter = filter;
  if (body.knn && body.query) {
    body.rank = f.get("fusion") === "linear"
      ? { linear: { vector_weight: +f.get("vw"), text_weight: +(1 - f.get("vw")).toFixed(3) } }
      : { rrf: { rank_constant: 60 } };
  }
  body.profile = true;
  return body;
}

function displayJson(body) {
  return JSON.stringify(body, (key, v) => {
    if (key === "query_vector" && Array.isArray(v)) {
      return `[${v.slice(0, 4).map((x) => x.toFixed(4)).join(", ")}, … ${v.length} floats]`;
    }
    return v;
  }, 2);
}

function renderResults(r, body) {
  const hits = r.hits.hits;
  const p = r.profile || {};
  $("#pg-summary").textContent = `${hits.length} hits · ${(r.took_micros / 1000).toFixed(2)} ms on the server`;
  const tag = (k, v) => (v == null || v === "" ? "" : `<span class="tag">${esc(k)} <b>${esc(v)}</b></span>`);
  $("#pg-profile").innerHTML =
    tag("knn", p.knn_strategy) + tag("vectors scored", p.knn_strategy ? fmtInt(p.vectors_scored) : null) +
    tag("filter matches", p.filter_matches >= 0 ? fmtInt(p.filter_matches) : null) +
    tag("knn hits", p.knn_strategy ? p.knn_hits : null) + tag("text hits", body.query ? p.text_hits : null) +
    tag("fusion", p.fusion);
  const max = Math.max(...hits.map((h) => h._score), 1e-9);
  $("#pg-results").innerHTML = hits.length ? hits.map((h, i) => {
    const s = h._source || {};
    const pct = Math.max(2, Math.min(100, (h._score / max) * 100));
    return `<li class="result"><span class="rank">${i + 1}</span><div>` +
      `<div class="result-title">${esc(s.text || h._id)}</div>` +
      `<div class="result-meta"><span class="tag">id <b>${esc(h._id)}</b></span>${sourceTags(s, 6)}` +
      ` <a href="#playground" class="more" data-like="${esc(h._id)}">more like this</a></div></div>` +
      `<div class="score">${h._score.toFixed(4)}<div class="score-bar"><span style="width:${pct}%"></span></div></div></li>`;
  }).join("") : `<li class="empty">No hits. Loosen the filters or add a vector.</li>`;
  for (const h of hits) rememberFields(h._source);
}

function setRequest(body) {
  pg.lastBody = body;
  $("#pg-request").textContent = `POST /${currentIndex().index}/_search\n${displayJson(body)}`;
}

async function runSearch(e) {
  e?.preventDefault();
  const idx = currentIndex();
  if (!idx) { toast("Load the demo catalogue or create an index first", true); return; }
  try {
    const vector = await queryVector();
    const body = buildBody(vector);
    if (!body.knn && !body.query) throw new Error("Add a query vector or a text query.");
    setRequest(body);
    const r = await api("POST", `/${encodeURIComponent(idx.index)}/_search`, body);
    renderResults(r, body);
  } catch (err) {
    toast(err.message, true);
  }
}

async function compareStrategies() {
  const idx = currentIndex();
  if (!idx) return;
  try {
    const vector = await queryVector();
    if (!vector) throw new Error("Strategy comparison needs a query vector.");
    const path = `/${encodeURIComponent(idx.index)}/_search`;
    const results = {};
    for (const s of ["exact", "auto", "filtered_traversal", "two_hop"]) {
      const body = buildBody(vector, { strategy: s, vectorOnly: true });
      body._source = false;
      let best = null;
      for (let rep = 0; rep < 3; rep++) { // best of three: smooths JIT and scheduler noise
        const r = await api("POST", path, body);
        if (!best || r.took_micros < best.took_micros) best = r;
      }
      results[s] = best;
    }
    const truth = new Set(results.exact.hits.hits.map((h) => h._id));
    $("#pg-compare-table tbody").innerHTML = ["auto", "exact", "filtered_traversal", "two_hop"].map((s) => {
      const r = results[s];
      const ids = r.hits.hits.map((h) => h._id);
      const recall = truth.size ? ids.filter((id) => truth.has(id)).length / truth.size : 1;
      return `<tr><td>${s}</td><td>${esc(r.profile?.knn_strategy ?? "")}</td>` +
        `<td class="num">${fmtInt(r.profile?.vectors_scored)}</td><td class="num">${fmtInt(r.took_micros)}</td>` +
        `<td class="num">${fmtRecall(recall)}</td></tr>`;
    }).join("");
    $("#pg-compare-card").hidden = false;
    if (!buildFilter()) toast("No filter set: strategies only differ once a filter narrows the candidates");
  } catch (err) {
    toast(err.message, true);
  }
}

function curlCommand() {
  if (!pg.lastBody) return "";
  const json = JSON.stringify(pg.lastBody).replace(/'/g, "'\\''");
  return `curl -s -X POST '${location.origin}/${currentIndex().index}/_search' -H 'Content-Type: application/json' -d '${json}'`;
}

/* ------------------------------------------------------------------ benchmark lab */

const SERIES_SLOT = { "HNSW": "--series-1", "IVF": "--series-2", "IVF int8": "--series-3" };
const seriesVar = (name) => SERIES_SLOT[name] || (name.startsWith("IVF-PQ") ? "--series-4" : "--series-1");
const STRATEGIES = ["auto", "exact", "filtered_traversal", "two_hop"];
const STRATEGY_SLOT = { auto: "--series-1", exact: "--series-2", filtered_traversal: "--series-3", two_hop: "--series-4" };

const bench = {
  defaults: null, job: null, pollTimer: null,
  hiddenPareto: new Set(), hiddenFilter: new Set(),
};

const PRESETS = {
  quick: { n: 20000, dims: 64, queries: 300, spread: 1.5 },
  standard: { n: 100000, dims: 128, queries: 500, spread: 1.5 },
  stress: { n: 50000, dims: 128, queries: 300, spread: 2.5 },
  filters: { n: 50000, dims: 64, queries: 300, spread: 1.5, ef_search: [], nprobes: [], quantizations: [] },
};

const csv = (s) => String(s || "").split(/[\s,]+/).filter(Boolean).map(Number).filter((x) => !isNaN(x));
const simName = (s) => ({ EUCLIDEAN: "l2_norm", DOT_PRODUCT: "dot_product", COSINE: "cosine", MAX_INNER_PRODUCT: "max_inner_product" }[s] || String(s).toLowerCase());

function derived(n, dims) {
  return {
    clusters: Math.max(10, Math.floor(n / 500)),
    nlist: Math.max(16, Math.floor(Math.sqrt(n)) * 2),
    pq_m: Math.max(1, Math.floor(dims / 4)),
  };
}

function fillBenchForm(spec) {
  const f = $("#bench-form");
  const set = (name, v) => { if (f.elements[name]) f.elements[name].value = v; };
  for (const k of ["n", "dims", "clusters", "spread", "queries", "k", "threads", "hnsw_m", "hnsw_ef_construction", "nlist", "pq_m"]) {
    if (spec[k] != null) set(k, spec[k]);
  }
  if (spec.similarity) set("similarity", simName(spec.similarity));
  if (spec.ef_search) set("ef_search", spec.ef_search.join(", "));
  if (spec.nprobes) set("nprobes", spec.nprobes.join(", "));
  if (spec.selectivities) set("selectivities", spec.selectivities.join(", "));
  if (spec.quantizations) {
    const q = spec.quantizations.map((x) => String(x).toLowerCase());
    for (const c of $$("#bench-quant input")) c.checked = q.includes(c.value);
  }
  if (spec.strategies) {
    const s = spec.strategies.map((x) => String(x).toLowerCase());
    for (const c of $$("#bench-strategies input")) c.checked = s.includes(c.value);
  }
}

function applyPreset(name) {
  const d = bench.defaults?.spec || {};
  const p = PRESETS[name];
  fillBenchForm({
    ...d, ...derived(p.n, p.dims),
    ef_search: d.ef_search, nprobes: d.nprobes, quantizations: d.quantizations,
    selectivities: d.selectivities, strategies: d.strategies, ...p,
  });
  for (const c of $$(".presets .chip")) c.setAttribute("aria-pressed", String(c.dataset.preset === name));
  updateBenchHint();
}

function readBenchForm() {
  const f = new FormData($("#bench-form"));
  const num = (k) => +f.get(k);
  return {
    n: num("n"), dims: num("dims"), clusters: num("clusters"), spread: num("spread"),
    queries: num("queries"), k: num("k"), similarity: f.get("similarity"), threads: num("threads"),
    hnsw_m: num("hnsw_m"), hnsw_ef_construction: num("hnsw_ef_construction"), ef_search: csv(f.get("ef_search")),
    nlist: num("nlist"), pq_m: num("pq_m"), nprobes: csv(f.get("nprobes")),
    quantizations: $$("#bench-quant input:checked").map((c) => c.value),
    selectivities: csv(f.get("selectivities")),
    strategies: $$("#bench-strategies input:checked").map((c) => c.value),
  };
}

function updateBenchHint() {
  const l = bench.defaults?.limits;
  if (!l) return;
  const s = readBenchForm();
  const values = s.n * s.dims;
  const over = s.n > l.max_n || s.dims > l.max_dims || values > l.max_values || s.queries > l.max_queries;
  $("#bench-limits").innerHTML =
    `${fmtCompact(values)} values (${fmtMb(values * 4 / 1048576)} MB of float32). ` +
    `Server limits: ${fmtCompact(l.max_n)} vectors, ${fmtInt(l.max_dims)} dims, ${fmtCompact(l.max_values)} values, ` +
    `${fmtInt(l.max_queries)} queries; ${l.cores} cores available.` +
    (over ? ` <b>This spec exceeds a limit.</b>` : "");
}

async function initBench() {
  if (bench.defaults) return;
  try {
    bench.defaults = await api("GET", "/_bench/_defaults");
    serverLimits = bench.defaults.limits;
    applyPreset("quick");
    const { jobs } = await api("GET", "/_bench");
    fillHistory(jobs);
    const running = jobs.find((j) => j.status === "running" || j.status === "queued");
    const latest = running || jobs.find((j) => j.status === "done");
    if (latest) await loadJob(latest.id, !!running);
  } catch (err) {
    toast(`Could not load benchmark defaults: ${err.message}`, true);
  }
}

function fillHistory(jobs) {
  const sel = $("#bench-history");
  const cur = sel.value;
  sel.innerHTML = `<option value="">Previous runs…</option>` + jobs.map((j) =>
    `<option value="${esc(j.id)}">${esc(new Date(j.created_at).toLocaleTimeString())} · ${esc(j.data)} · ${esc(j.status)}</option>`).join("");
  sel.value = jobs.some((j) => j.id === cur) ? cur : "";
}

async function loadJob(id, follow) {
  clearTimeout(bench.pollTimer);
  const job = await api("GET", `/_bench/${id}`);
  bench.job = job;
  renderBench(job);
  if (follow && (job.status === "running" || job.status === "queued")) {
    bench.pollTimer = setTimeout(() => loadJob(id, true), 700);
  } else if (follow) {
    api("GET", "/_bench").then((r) => fillHistory(r.jobs)).catch(() => {});
    if (job.status === "done") toast(`Benchmark finished in ${fmtDuration(job.elapsed_ms)}`);
    if (job.status === "failed") toast(`Benchmark failed: ${job.error}`, true);
  }
}

async function runBench(e) {
  e.preventDefault();
  const spec = readBenchForm();
  try {
    const job = await api("POST", "/_bench", spec);
    bench.hiddenPareto.clear();
    bench.hiddenFilter.clear();
    $("#bench-history").value = "";
    await loadJob(job.id, true);
  } catch (err) {
    if (err.status === 409) {
      toast("A benchmark is already running; showing it", true);
      const { jobs } = await api("GET", "/_bench");
      const running = jobs.find((j) => j.status === "running" || j.status === "queued");
      if (running) loadJob(running.id, true);
    } else {
      toast(err.message, true);
    }
  }
}

function renderBench(job) {
  const active = job.status === "running" || job.status === "queued";
  $("#bench-run").disabled = active;
  $("#bench-cancel").disabled = !active;
  $("#bench-title").textContent = `Results · ${job.data}`;
  $("#bench-progress").hidden = !active;
  $("#bench-progress-fill").style.width = `${Math.round((job.progress || 0) * 100)}%`;
  $("#bench-phase").textContent = active ? job.phase || "starting…" : "";
  $("#bench-elapsed").textContent = fmtDuration(job.elapsed_ms);
  const rows = job.rows || [];
  $("#bench-empty").hidden = rows.length > 0 || active;
  if (!active && !rows.length) {
    $("#bench-empty").hidden = false;
    $("#bench-empty").textContent = job.status === "failed" ? `Run failed: ${job.error}` : "This run produced no rows.";
  }
  renderHeadline(job, rows);
  renderPareto(rows);
  renderFilterCharts(rows);
  renderMemory(rows);
  renderBenchTable(rows);
}

function bestAt(rows, minRecall) {
  const ok = rows.filter((r) => r.recall >= minRecall);
  return ok.length ? ok.reduce((a, b) => (b.qps > a.qps ? b : a)) : null;
}

function renderHeadline(job, rows) {
  const ann = rows.filter((r) => r.suite === "ann");
  const exact = ann.find((r) => r.series === "Exact");
  const hnsw = ann.filter((r) => r.series === "HNSW");
  const ivf = ann.filter((r) => r.series.startsWith("IVF"));
  const tiles = [];
  if (exact) tiles.push(stat("Exact scan", `${fmtCompact(exact.qps)} QPS`, `p99 ${fmtMs(exact.p99_ms)} ms · the baseline`));
  const h = bestAt(hnsw, 0.95);
  if (h) tiles.push(stat("HNSW at ≥ 0.95 recall", `${fmtCompact(h.qps)} QPS`,
    `ef=${h.knob_value} · recall ${fmtRecall(h.recall)}${exact ? ` · ${(h.qps / exact.qps).toFixed(1)}× exact` : ""}`));
  const v = bestAt(ivf, 0.95);
  if (v) tiles.push(stat("Best IVF at ≥ 0.95 recall", `${fmtCompact(v.qps)} QPS`, `${v.series}, nprobe=${v.knob_value} · recall ${fmtRecall(v.recall)}`));
  const f32 = ivf.find((r) => r.series === "IVF");
  const i8 = ivf.find((r) => r.series === "IVF int8");
  if (f32 && i8) tiles.push(stat("int8 memory saving", `${(f32.hot_mb / i8.hot_mb).toFixed(1)}×`, `${fmtMb(i8.hot_mb)} MB hot vs ${fmtMb(f32.hot_mb)} MB float`));
  const filt = rows.filter((r) => r.suite === "filter");
  if (filt.length) {
    const minSel = Math.min(...filt.map((r) => r.selectivity));
    const auto = filt.find((r) => r.selectivity === minSel && r.knob_value === "auto");
    if (auto) tiles.push(stat(`Auto planner at ${fmtPct(minSel)} filter`, `recall ${fmtRecall(auto.recall)}`, `ran as ${auto.strategy_used}`));
  }
  if (!tiles.length && (job.status === "running" || job.status === "queued")) {
    tiles.push(stat("Status", job.status, "results stream in per configuration"));
  }
  $("#bench-headline").innerHTML = tiles.join("");
}

function renderPareto(rows) {
  const ann = rows.filter((r) => r.suite === "ann");
  const series = [];
  for (const r of ann) {
    if (r.series === "Exact") continue;
    let s = series.find((x) => x.name === r.series);
    if (!s) series.push((s = { name: r.series, colorVar: seriesVar(r.series), points: [] }));
    s.points.push({ x: r.recall, y: r.qps, row: r });
  }
  const card = $("#chart-pareto-card");
  card.hidden = !series.length;
  if (!series.length) return;
  const exact = ann.find((r) => r.series === "Exact");
  const minRecall = Math.min(...series.flatMap((s) => s.points.map((p) => p.x)));
  const draw = () => Charts.line($("#chart-pareto"), {
    series, hidden: bench.hiddenPareto,
    x: { label: "Recall@k", min: Math.max(0, Math.floor(minRecall * 10) / 10 - 0.02), max: 1, format: (v) => v.toFixed(2) },
    y: { label: "Queries per second (log)", log: true },
    refLines: exact ? [{ y: exact.qps, label: `Exact scan · ${fmtCompact(exact.qps)} QPS` }] : [],
    tip: (s, p) => [[p.row.knob, p.row.knob_value], ["recall", fmtRecall(p.row.recall)], ["QPS", fmtInt(p.row.qps)],
      ["p99", `${fmtMs(p.row.p99_ms)} ms`], ["scored / query", fmtInt(p.row.scored_per_query)]],
  });
  Charts.legend($("#legend-pareto"), series, bench.hiddenPareto, () => { renderPareto(rows); });
  draw();
}

function renderFilterCharts(rows) {
  const filt = rows.filter((r) => r.suite === "filter");
  $("#filter-charts").hidden = !filt.length;
  if (!filt.length) return;
  const sels = [...new Set(filt.map((r) => r.selectivity))].sort((a, b) => b - a);
  const present = STRATEGIES.filter((s) => filt.some((r) => r.knob_value === s));
  const lookup = (sel, s) => filt.find((r) => r.selectivity === sel && r.knob_value === s);
  const mk = (metric) => present.map((s) => ({
    name: s, colorVar: STRATEGY_SLOT[s], values: sels.map((sel) => lookup(sel, s)?.[metric] ?? null),
  }));
  const groups = sels.map((s) => `${fmtPct(s)} pass`);
  const tip = (gi, s) => {
    const r = lookup(sels[gi], s.name);
    return [["executed as", r.strategy_used], ["scored / query", fmtInt(r.scored_per_query)],
      ["recall", fmtRecall(r.recall)], ["QPS", fmtInt(r.qps)], ["p99", `${fmtMs(r.p99_ms)} ms`]];
  };
  const rerender = () => renderFilterCharts(rows);
  Charts.legend($("#legend-filter"), mk("qps"), bench.hiddenFilter, rerender, true);
  Charts.legend($("#legend-filter-2"), mk("qps"), bench.hiddenFilter, rerender, true);
  Charts.columns($("#chart-filter-cost"), { groups, series: mk("scored_per_query"), hidden: bench.hiddenFilter,
    y: { label: "Vectors scored / query", log: true }, tip });
  Charts.columns($("#chart-filter-recall"), { groups, series: mk("recall"), hidden: bench.hiddenFilter,
    y: { label: "Recall@k", max: 1, format: (v) => v.toFixed(1) }, tip });
}

function renderMemory(rows) {
  const seen = new Map();
  for (const r of rows) if (r.suite === "ann" && !seen.has(r.series)) seen.set(r.series, r);
  const items = [...seen.values()].map((r) => ({ label: r.series === "Exact" ? "Flat (exact)" : r.series, value: r.hot_mb, row: r }));
  $("#chart-memory-card").hidden = items.length < 2;
  if (items.length < 2) return;
  $("#chart-memory").style.height = `${Math.max(120, items.length * 40)}px`;
  Charts.hbars($("#chart-memory"), {
    items, format: (v) => `${fmtMb(v)} MB`, colorVar: "--series-1",
    tip: (it) => [["working set (est.)", `${fmtMb(it.value)} MB`], ["index", it.row.index_description], ["build", `${it.row.build_seconds.toFixed(2)} s`]],
  });
}

function benchRowCells(r) {
  return [
    r.series, `${r.knob}=${r.knob_value}`, r.selectivity != null ? fmtPct(r.selectivity) : "–",
    fmtRecall(r.recall), fmtInt(r.qps), fmtMs(r.p50_ms), fmtMs(r.p99_ms), fmtInt(r.scored_per_query),
    fmtMb(r.hot_mb), r.strategy_used,
  ];
}

function renderBenchTable(rows) {
  $("#bench-table-card").hidden = !rows.length;
  $("#bench-table tbody").innerHTML = rows.map((r) => {
    const c = benchRowCells(r);
    const swatch = r.suite === "filter" ? STRATEGY_SLOT[r.knob_value] : r.series === "Exact" ? null : seriesVar(r.series);
    return `<tr><td>${swatch ? `<span class="key" style="background:var(${swatch})"></span>` : ""}${esc(c[0])}</td>` +
      `<td>${esc(c[1])}</td>` + c.slice(2, 9).map((v) => `<td class="num">${esc(v)}</td>`).join("") +
      `<td>${esc(c[9])}</td></tr>`;
  }).join("");
}

function benchMarkdown() {
  const job = bench.job;
  if (!job?.rows?.length) return "";
  const head = ["Index", "Setting", "Filter", "Recall", "QPS", "p50 ms", "p99 ms", "Scored", "MB", "Executed as"];
  const lines = [`**${job.data}**`, "", `| ${head.join(" | ")} |`, `|${head.map((_, i) => (i >= 2 && i <= 8 ? "---:" : "---")).join("|")}|`];
  for (const r of job.rows) lines.push(`| ${benchRowCells(r).join(" | ")} |`);
  return lines.join("\n");
}

function downloadBench() {
  const job = bench.job;
  if (!job) return;
  const blob = new Blob([JSON.stringify({ id: job.id, data: job.data, spec: job.spec, rows: job.rows }, null, 2)], { type: "application/json" });
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = `vse-benchmark-${job.id}.json`;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 1000);
}

/* ------------------------------------------------------------------ HNSW explorer */

const viz = { graph: null, search: null, anim: null, progress: 1, lastQuery: null, pending: false };

async function buildGraph(e) {
  e?.preventDefault();
  const f = new FormData($("#viz-build"));
  const body = { n: +f.get("n"), m: +f.get("m"), ef_construction: +f.get("ef_construction"), clusters: +f.get("clusters") };
  const btn = $("#viz-build button");
  btn.disabled = true;
  try {
    const g = await api("POST", "/_viz/hnsw/build", body);
    viz.graph = g;
    viz.search = null;
    viz.lastQuery = null;
    const top = g.edges.length - 1;
    $("#viz-layer").innerHTML = g.edges.map((layer, i) =>
      `<option value="${i}">${i === 0 ? "Layer 0 (base)" : `Layer ${i}`} · ${fmtInt(layer.length)} edges</option>`).join("");
    const perLayer = g.edges.map((_, l) => g.levels.filter((lv) => lv >= l).length);
    $("#viz-graph-stats").textContent =
      `Nodes per layer: ${perLayer.map((c, l) => `L${l} ${fmtInt(c)}`).join(" · ")}`;
    $("#viz-stats").innerHTML =
      stat("Points", fmtInt(g.n), `m=${g.m}, ef_construction=${g.ef_construction}`) +
      stat("Layers", String(top + 1), `${fmtInt(perLayer[1] || 0)} nodes above the base`) +
      stat("Avg degree (L0)", g.avg_degree0.toFixed(1), `cap ${2 * g.m}`) +
      stat("Reachable", fmtPct(g.connectivity), `built in ${g.build_ms.toFixed(0)} ms`);
    $("#viz-summary").textContent = "Click the canvas to search";
    drawViz();
  } catch (err) {
    toast(err.message, true);
  } finally {
    btn.disabled = false;
  }
}

function vizFilterFraction() { return +$("#viz-filter").value / 100; }

function passes(i) {
  const f = vizFilterFraction();
  return f >= 1 || viz.graph.attr[i] < f * 10000;
}

function canvasGeometry() {
  const c = $("#viz-canvas");
  const dpr = window.devicePixelRatio || 1;
  const size = Math.round(c.clientWidth || 600);
  if (c.width !== Math.round(size * dpr) || c.height !== Math.round(size * dpr)) {
    c.width = Math.round(size * dpr);
    c.height = Math.round(size * dpr);
  }
  const pad = 14;
  return {
    c, ctx: c.getContext("2d"), dpr, size, pad,
    X: (x) => pad + x * (size - 2 * pad),
    Y: (y) => size - pad - y * (size - 2 * pad),
    inv: (px, py) => [(px - pad) / (size - 2 * pad), (size - pad - py) / (size - 2 * pad)],
  };
}

function drawViz() {
  const g = viz.graph;
  const geo = canvasGeometry();
  const { ctx, dpr, size, X, Y } = geo;
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, size, size);
  ctx.fillStyle = cssVar("--surface-1");
  ctx.fillRect(0, 0, size, size);
  if (!g) {
    ctx.fillStyle = cssVar("--text-secondary");
    ctx.font = "14px system-ui, sans-serif";
    ctx.textAlign = "center";
    ctx.fillText("Building graph…", size / 2, size / 2);
    return;
  }
  const P = g.points;
  const layer = +$("#viz-layer").value || 0;
  const filtered = vizFilterFraction() < 1;

  // edges of the selected layer
  ctx.lineWidth = layer === 0 ? 0.6 : 1.1;
  ctx.strokeStyle = layer === 0 ? cssVar("--edge") : cssVar("--text-secondary");
  ctx.globalAlpha = layer === 0 ? 1 : 0.55;
  ctx.beginPath();
  for (const [a, b] of g.edges[layer] || []) {
    ctx.moveTo(X(P[a][0]), Y(P[a][1]));
    ctx.lineTo(X(P[b][0]), Y(P[b][1]));
  }
  ctx.stroke();
  ctx.globalAlpha = 1;

  // points; filtered-out points fade
  const pointColor = cssVar("--point");
  for (let i = 0; i < P.length; i++) {
    const ok = !filtered || passes(i);
    ctx.globalAlpha = ok ? 0.9 : 0.18;
    ctx.fillStyle = pointColor;
    ctx.beginPath();
    ctx.arc(X(P[i][0]), Y(P[i][1]), 2, 0, Math.PI * 2);
    ctx.fill();
  }
  ctx.globalAlpha = 1;
  // upper-layer nodes on top, size grows with level
  ctx.fillStyle = cssVar("--text-primary");
  for (let i = 0; i < P.length; i++) {
    if (g.levels[i] < 1) continue;
    ctx.globalAlpha = !filtered || passes(i) ? 0.8 : 0.25;
    ctx.beginPath();
    ctx.arc(X(P[i][0]), Y(P[i][1]), 1.6 + g.levels[i] * 0.9, 0, Math.PI * 2);
    ctx.fill();
  }
  ctx.globalAlpha = 1;

  const s = viz.search;
  if (!s) return;
  const surface = cssVar("--surface-1");
  const visit = cssVar("--series-2");
  const hitC = cssVar("--series-1");
  const exactC = cssVar("--series-3");
  const steps = Math.floor(s.trace.length * viz.progress);

  // traversal path through the upper layers: consecutive scored nodes on the same layer > 0
  ctx.strokeStyle = visit;
  ctx.lineWidth = 1.5;
  for (let i = 0; i < steps; i++) {
    const [node, lyr, scored] = s.trace[i];
    const x = X(P[node][0]), y = Y(P[node][1]);
    if (scored) {
      ctx.fillStyle = visit;
      ctx.beginPath();
      ctx.arc(x, y, lyr > 0 ? 4 : 3, 0, Math.PI * 2);
      ctx.fill();
    } else {
      ctx.beginPath();
      ctx.arc(x, y, 3.5, 0, Math.PI * 2);
      ctx.stroke();
    }
  }
  // exact scan fallback: every filter match was scored
  if (viz.progress >= 1 && s.strategy.includes("exact") && s.filter_matches) {
    ctx.fillStyle = visit;
    ctx.globalAlpha = 0.65;
    for (const i of s.filter_matches) {
      ctx.beginPath();
      ctx.arc(X(P[i][0]), Y(P[i][1]), 2.6, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.globalAlpha = 1;
  }
  if (viz.progress >= 1) {
    ctx.lineWidth = 2;
    ctx.strokeStyle = exactC;
    for (const i of s.exact) {
      ctx.beginPath();
      ctx.arc(X(P[i][0]), Y(P[i][1]), 8, 0, Math.PI * 2);
      ctx.stroke();
    }
    for (const i of s.hits) {
      ctx.beginPath();
      ctx.arc(X(P[i][0]), Y(P[i][1]), 5, 0, Math.PI * 2);
      ctx.fillStyle = hitC;
      ctx.fill();
      ctx.lineWidth = 2;
      ctx.strokeStyle = surface;
      ctx.stroke();
    }
  }
  // query crosshair
  const [qx, qy] = [X(s.query[0]), Y(s.query[1])];
  ctx.strokeStyle = cssVar("--text-primary");
  ctx.lineWidth = 2;
  ctx.beginPath();
  ctx.moveTo(qx - 9, qy); ctx.lineTo(qx + 9, qy);
  ctx.moveTo(qx, qy - 9); ctx.lineTo(qx, qy + 9);
  ctx.stroke();
}

async function vizSearch(x, y, animate) {
  if (!viz.graph) return;
  viz.lastQuery = [x, y];
  const body = { x, y, k: +$("#viz-k").value, ef: +$("#viz-ef").value, strategy: $("#viz-strategy").value };
  if (vizFilterFraction() < 1) body.filter_fraction = vizFilterFraction();
  try {
    const r = await api("POST", "/_viz/hnsw/search", body);
    r.query = [x, y];
    viz.search = r;
    const n = viz.graph.n;
    const matches = r.filter_matches ? r.filter_matches.length : n;
    $("#viz-summary").textContent =
      `${r.strategy} · scored ${fmtInt(r.scored)} of ${fmtInt(n)} (${fmtPct(r.scored / n)}) · recall ${fmtRecall(r.recall)}` +
      (r.filter_matches ? ` · ${fmtInt(matches)} pass the filter` : "");
    cancelAnimationFrame(viz.anim);
    if (animate && $("#viz-animate").checked && r.trace.length) {
      const duration = Math.min(2600, 500 + r.trace.length * 6);
      const t0 = performance.now();
      const tick = (t) => {
        viz.progress = Math.min(1, (t - t0) / duration);
        drawViz();
        if (viz.progress < 1) viz.anim = requestAnimationFrame(tick);
      };
      viz.progress = 0;
      viz.anim = requestAnimationFrame(tick);
    } else {
      viz.progress = 1;
      drawViz();
    }
  } catch (err) {
    toast(err.message, true);
  }
}

const vizRerun = debounce(() => {
  if (viz.lastQuery) vizSearch(viz.lastQuery[0], viz.lastQuery[1], false);
  else drawViz();
}, 120);

function initExplorer() {
  if (viz.graph || viz.pending) { drawViz(); return; }
  viz.pending = true;
  drawViz();
  buildGraph().then(() => {
    viz.pending = false;
    const centre = viz.graph.points[Math.floor(viz.graph.n / 3)];
    vizSearch(centre[0], centre[1], true);
  });
}

/* ------------------------------------------------------------------ wiring */

function wire() {
  window.addEventListener("hashchange", showTab);
  $("#theme-toggle").addEventListener("click", () => {
    const next = effectiveTheme() === "dark" ? "light" : "dark";
    localStorage.setItem("vse-theme", next);
    applyTheme(next);
  });
  matchMedia("(prefers-color-scheme: dark)").addEventListener("change", () => window.dispatchEvent(new Event("vse:theme")));

  // overview
  $("#demo-form").addEventListener("submit", loadDemo);
  $("#refresh-indices").addEventListener("click", () => loadIndices().catch((e) => toast(e.message, true)));
  $("#indices-table").addEventListener("click", (e) => {
    const a = e.target.closest("[data-search]");
    if (!a) return;
    $("#pg-index").value = a.dataset.search;
    pgIndexChanged();
  });

  // playground
  $("#pg-index").addEventListener("change", pgIndexChanged);
  $("#pg-random-doc").addEventListener("click", () => randomDoc().catch((e) => toast(e.message, true)));
  $("#pg-doc").addEventListener("change", previewDoc);
  $("#pg-add-filter").addEventListener("click", () => addFilterRow());
  $("#search-form").addEventListener("submit", runSearch);
  $("#pg-compare").addEventListener("click", compareStrategies);
  $("#pg-copy-curl").addEventListener("click", () => copyText(curlCommand(), "curl command"));
  $("#pg-results").addEventListener("click", (e) => {
    const a = e.target.closest("[data-like]");
    if (!a) return;
    e.preventDefault();
    $("#search-form").elements.vsource.value = "doc";
    $("#pg-doc").value = a.dataset.like;
    previewDoc();
    runSearch();
    window.scrollTo({ top: 0, behavior: "smooth" });
  });

  // benchmark
  for (const chip of $$(".presets .chip")) chip.addEventListener("click", () => applyPreset(chip.dataset.preset));
  $("#bench-form").addEventListener("submit", runBench);
  $("#bench-form").addEventListener("input", (e) => {
    const f = $("#bench-form").elements;
    if (e.target.name === "n" || e.target.name === "dims") {
      const d = derived(+f.n.value, +f.dims.value);
      f.clusters.value = d.clusters; f.nlist.value = d.nlist; f.pq_m.value = d.pq_m;
    }
    for (const c of $$(".presets .chip")) c.setAttribute("aria-pressed", "false");
    updateBenchHint();
  });
  $("#bench-cancel").addEventListener("click", async () => {
    if (!bench.job) return;
    await api("DELETE", `/_bench/${bench.job.id}`).catch((e) => toast(e.message, true));
    toast("Cancelling after the current measurement…");
  });
  $("#bench-history").addEventListener("change", (e) => { if (e.target.value) loadJob(e.target.value, false); });
  $("#bench-copy-md").addEventListener("click", () => copyText(benchMarkdown(), "Markdown table"));
  $("#bench-download").addEventListener("click", downloadBench);

  // explorer
  $("#viz-build").addEventListener("submit", (e) => {
    buildGraph(e).then(() => {
      if (viz.graph) {
        const c = viz.graph.points[Math.floor(viz.graph.n / 3)];
        vizSearch(c[0], c[1], true);
      }
    });
  });
  $("#viz-canvas").addEventListener("click", (e) => {
    if (!viz.graph) return;
    const geo = canvasGeometry();
    const r = geo.c.getBoundingClientRect();
    const [x, y] = geo.inv((e.clientX - r.left) * (geo.size / r.width), (e.clientY - r.top) * (geo.size / r.height));
    vizSearch(Math.min(1, Math.max(0, x)), Math.min(1, Math.max(0, y)), true);
  });
  $("#viz-filter").addEventListener("input", () => {
    const f = vizFilterFraction();
    $("#viz-filter-label").textContent = `${Math.round(f * 100)}% of points pass`;
    drawViz();
    vizRerun();
  });
  for (const id of ["#viz-k", "#viz-ef", "#viz-strategy"]) $(id).addEventListener("change", vizRerun);
  $("#viz-layer").addEventListener("change", drawViz);

  // charts and canvas follow resize and theme
  const rerenderAll = debounce(() => {
    if (bench.job && !$("#tab-bench").hidden) renderBench(bench.job);
    if (!$("#tab-explorer").hidden) drawViz();
  }, 80);
  window.addEventListener("resize", rerenderAll);
  window.addEventListener("vse:theme", rerenderAll);
  window.addEventListener("vse:tab", rerenderAll);
}

tabInit.bench = initBench;
tabInit.explorer = initExplorer;
tabInit.overview = () => loadIndices().catch(() => {});
tabInit.playground = () => {
  if (!$("#pg-doc").value && currentIndex()) pgIndexChanged();
};

async function main() {
  const saved = localStorage.getItem("vse-theme");
  if (saved) applyTheme(saved);
  wire();
  addFilterRow("category", "term", "");
  pollHealth();
  setInterval(pollHealth, 10000);
  try {
    const d = await api("GET", "/_bench/_defaults");
    bench.defaults = null; // initBench fills the form from its own copy
    serverLimits = d.limits;
  } catch { /* optional */ }
  await loadIndices().catch(() => {});
  showTab();
}

main();
