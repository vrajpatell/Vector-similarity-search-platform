# Design: vse, a vector + hybrid search engine

| | |
|---|---|
| **Status** | Implemented (v0.1); sections marked *Future work* are proposals |
| **Audience** | Engineers working on search, storage and API; reviewers in other time zones |
| **Feedback** | Open a GitHub issue using the *Design proposal* template, or comment on the PR |

## 1. Problem

Applications that ship semantic search usually need three things at once:

1. **Approximate nearest neighbour (ANN) search** over dense embeddings, with tunable
   recall/latency/memory trade-offs.
2. **Structured filters** (tenant, category, price, ACLs) applied *during* the vector search, not
   after it. Post-filtering a top-k list silently returns fewer than k results, or none.
3. **Hybrid relevance.** Lexical BM25 still wins on exact identifiers, rare terms and product codes,
   so production systems combine both retrievers.

They also need it to be durable and operable: crash-safe writes, observability, and a familiar API.
vse implements all of this in core Java (JDK 21 + Jackson) so every moving part is visible and
benchmarkable.

### Goals
- HNSW and IVF indices that are **safe for concurrent inserts and searches** without a global lock.
- **Filter-aware ANN** that keeps recall high from 100% down to 0.1% selectivity.
- **Quantization** (int8 scalar, product quantization) with exact rescoring.
- Durable writes (WAL + snapshots) with **bounded recovery time** and torn-write detection.
- An **Elasticsearch-compatible** API subset, so existing clients and habits transfer.
- Reproducible **benchmarks** for every performance claim.

### Non-goals (v0.2)
- Distribution (sharding, replication). The single-index design is deliberately shard-shaped; see §9.
- Index persistence without a rebuild (the graph is rebuilt on recovery; see §6.3).
- Full query DSL / analyzers.

## 2. Architecture

```
            HTTP (JDK HttpServer, virtual thread per request)
                               │
                  HttpApi ── RequestParser (ES JSON DSL)
                               │
                     SearchEngine (index registry, background flush)
                               │
 ┌────────────────────────── SearchIndex ─────────────────────────────┐
 │  RW lock: ops share READ; flush/force-merge/close take WRITE          │
 │                                                                     │
 │  id → ord map   docs (PagedArray)   tombstones (ConcurrentBitSet)   │
 │  MetadataIndex: keyword/numeric/presence postings (PostingList)     │
 │  VectorIndex:  FlatIndex | HnswIndex | IvfIndex(+SQ/PQ)             │
 │  Bm25Index                                                          │
 │  WriteAheadLog (group commit)  +  SnapshotStore (atomic rename)     │
 └─────────────────────────────────────────────────────────────────────┘
```

Documents get a dense, monotonically increasing **ordinal**. All per-document structures are
arrays indexed by ordinal, and filters are bitsets over ordinals, so filter evaluation and the
handoff to vector search cost O(n/64) words, not hash lookups.

## 3. Vector indices

All indices implement `VectorIndex` (`add(ord, vector)`, `search(query, k, params, BitSet filter)`).
Scores follow Elasticsearch's transforms (`(1+cos)/2`, `1/(1+l2²)`, …): always non-negative and
higher-is-better, so they can be fused with BM25.

### 3.1 HNSW (`index/hnsw/HnswIndex`)

Standard HNSW (Malkov & Yashunin) with the diversity heuristic (Algorithm 4) both when selecting
neighbours and when pruning overfull lists. Layer 0 allows `2·m` links, upper layers `m`.

**Concurrency design.** The obvious approach, a global write lock, serializes ingest. We instead:

- Store vectors and nodes in `PagedArray`s: fixed-size pages that are never copied, so a
  concurrent resize can't lose a write. Only the small page directory is copied (copy-on-grow,
  volatile publish).
- Give every adjacency list (`NeighborArray`) its own monitor. **No thread ever holds two
  monitors**, which rules out deadlock by construction. Readers copy a list under its monitor
  into a thread-local buffer and traverse lock-free.
- Publish a node only by linking it, so the monitor release/acquire on the neighbour list gives
  readers a happens-before edge to the node's vector. The entry point is an immutable record in a
  volatile field, swapped under a tiny lock.
- Handle mutual selection: two concurrent inserts can pick each other, and the back-link
  de-duplicates.

Result: build throughput scales with cores (see `docs/BENCHMARKS.md`), and
`HnswIndexTest.concurrentBuildProducesAConnectedHighRecallGraph` checks connectivity and recall
of a graph built by 8 threads with interleaved searches.

*A race we found and fixed:* an early version appended a new node's forward links without
pruning, assuming its list was empty. Under contention, other inserts had already linked back into
it, so the list overflowed its cap. The ES comparison's parallel build surfaced it as an
`ArrayIndexOutOfBoundsException`. Forward links now go through the same add-and-prune path as back
links. `neighbourListsNeverExceedTheirCapUnderHighContention` (16 threads, m = 4) reproduces the
bug on the old code and guards the invariant.

**Search hot path.** Candidates and results are `NeighborQueue`s that pack `(score, node)` into one
`long` (sortable-int score in the high bits), so there are no objects per candidate and every
comparison is a single primitive compare. The visited set is an open-addressing `IntHashSet`
sized to the visit count, not the graph, so a query over 10M vectors doesn't allocate a 1.25 MB
bitmap.

### 3.2 IVF (`index/ivf/IvfIndex`)

k-means++ seeding + Lloyd iterations (parallel assignment) partition the space into `nlist` cells.
A query ranks centroids and scans the `nprobe` closest cells.

- **Correct from the first document.** Vectors are buffered and served by exact search until
  `training_threshold` vectors exist, then k-means trains once under the write lock and the
  buffered vectors are assigned in parallel.
- **Residual quantization.** Both quantizers encode `r = x − c` (vector minus its centroid).
  Residuals are centred with a far smaller range than raw vectors, so the same 8 bits per
  dimension give much finer resolution. Scoring decomposes as `q·x ≈ q·c + q·r̂`: `q·c` is computed
  once per probed cell, and L2 is derived from the stored `‖x̂‖²`.
- **int8 SQ**: clamps each value to a learned confidence interval (Lucene's `1 − 1/(d+1)`) and scores
  asymmetrically (float query × byte code, plus one correction term). 4× smaller.
- **PQ**: `m` sub-codebooks of 256 centroids. Queries build an `m×256` ADC lookup table once, then
  every code is scored with `m` table lookups. With `m = d/8` it is 32× smaller.
- **Exact rescoring.** Quantized scores pick `k × oversample` candidates, which are rescored with
  full-precision vectors. Only codes need to be memory resident (`hot_bytes` in stats); full
  vectors are touched for the rescore window only and could live on disk / in the page cache.
  This is the same two-phase shape Elasticsearch uses for quantized `dense_vector`.

### 3.3 Filtered search: an adaptive planner

The hard case in production vector search is the restrictive filter. Pure graph traversal that
skips non-matching nodes degrades in two ways: as selectivity drops it wanders through mostly
rejected nodes (cost blows up), and at extreme selectivity the matching subgraph fragments
(recall collapses). vse implements three strategies and picks one per query:

| strategy | what it does | wins when |
|---|---|---|
| `filtered_traversal` | walk the full graph, only collect matches (Lucene/ES behaviour) | permissive filters (≳30%) |
| `two_hop` | **ACORN-1** (Patel et al., SIGMOD 2024): never score rejected nodes; expand their neighbour lists instead so the search moves through the predicate subgraph's 2-hop neighbourhood | mid selectivity (~1–30%) |
| `exact` | scan only the matching docs | very selective filters (≲1%) or `matches ≤ ef` |

`AUTO` chooses from the filter's cardinality, which is known exactly because filters are
materialized bitsets. The choice of exact is **cost based**: what matters is how many documents
match, not what fraction of the index they are. A graph search scores roughly `ef × m` vectors,
and each graph visit costs about 3–4× a sequentially scanned vector (random memory access, the
visited set, the candidate queue). So `AUTO` scans whenever the filter matches at most
`exact_cost_ratio × ef × m` documents (default ratio 4, so 6,400 matches at `ef=100, m=16`), and
also below `exact_selectivity` (1%). Otherwise selectivity picks between the graph strategies:
two-hop below `two_hop_selectivity` (30%), filtered traversal above. It also enforces a **visit budget**: if traversal has scored as many
vectors as an exact scan of the filter would, it abandons the graph and finishes exactly. That
caps worst-case latency at "exact search over the matches", independent of how badly the graph
and the predicate correlate. Under `AUTO` it also falls back to exact when traversal returns
fewer than `min(k, matches)` results. That happens when the query sits far from everything that
passes the filter, so a two-hop search stalls in a neighbourhood with no matches (the playground's
"camp stove, filtered to shoes" query shows this). Forced strategies keep their raw behaviour so
the comparison views stay honest.

Measured on 100k×128 (see `docs/BENCHMARKS.md`): at 5% selectivity `two_hop` scores 15× fewer
vectors than `filtered_traversal` (1,408 vs 21,493) for 6× the QPS. At 0.5%, pure `two_hop`
collapses to 0.43 recall and `filtered_traversal` scores 85% of the corpus, while `AUTO` routes to
exact and gets 1.0 recall at ~67k QPS. The planner exists because no single strategy wins
everywhere.

The cost rule replaced a purely selectivity-based one, which sent a 20% filter on a 5k index
(1,000 matches) through two-hop traversal at 11K QPS when scanning the 1,000 matches ran at 92K.
Across 5k, 20k and 100k vector runs (`docs/BENCHMARKS.md`), `AUTO` now lands on the fastest
strategy or within noise of it in all twelve size/selectivity combinations measured.

The thresholds (`exact_selectivity`, `two_hop_selectivity`, `exact_cost_ratio`) are index
settings. A natural follow-up is to calibrate `exact_cost_ratio` online from the `profile` output
(vectors scored and time per strategy) instead of a constant.

### 3.4 Metadata postings (`engine/MetadataIndex`, `util/PostingList`)

Filters are answered from three posting maps:

- **Keyword**: field → normalized value → postings, for `term` and `terms`. 42, 42.0 and "42"
  share one key.
- **Numeric**: field → `ConcurrentSkipListMap<Double, postings>`, for `range`. Only JSON numbers
  are indexed, which is exactly what the range filter compares.
- **Presence**: field → postings, for `exists`.

Each posting list is a `PostingList`. It picks the smallest of three representations:

| representation | holds | cost |
|---|---|---|
| single | one ordinal, inline | ~40 B |
| sparse | unsorted `int[]`, grows 1.5x | 4 B per ordinal |
| dense | `ConcurrentBitSet` of 8 KiB pages | 8 KiB per 65,536-ordinal page touched |

A list promotes from sparse to dense when the array's next growth would exceed the pages its
ordinal range spans. Every list therefore stays within about 1.5x of its cheapest form. A
property test checks this for random sizes and spans. Compressed bitmaps (Roaring-style
containers) would only help between the two regimes, where the array already costs at most about
two pages, so they were not added.

**Concurrency.** Bulk indexing applies documents in parallel, so ordinals arrive out of order.
Single and sparse lists are updated under the list's monitor. Promotion runs under that monitor
too: it copies every ordinal into the new bit set and only then publishes it through a `volatile`
field. A writer that saw a non-dense list re-checks under the monitor, so no add can land in an
array that has already been copied. Dense lists are written lock-free with CAS. Readers take the
same path: lock-free when dense, otherwise under the monitor.

**Deletes.** Postings are append-only. Updates and deletes tombstone the old ordinal, filters are
masked by the tombstone set, and force merge rebuilds the maps from live documents.

Before v0.2 every value was a `ConcurrentBitSet`, and the first write paid a 16 KiB directory
page plus an 8 KiB bit page. 100k unique values cost 2.4 GB; they now cost 7 MB (see
`docs/BENCHMARKS.md`). Per-index figures are reported under `metadata` in `/{index}/_stats`, and
node totals, next to JVM heap, under `node.memory` in `/_stats`.

## 4. Text and hybrid search

`Bm25Index` is an inverted index (term → parallel `int[]` doc/freq postings) scored with Okapi BM25
(k1=1.2, b=0.75, Lucene's IDF). The analyzer does Unicode tokenization, lowercasing, stop words and
an S-stemmer. Deleted and replaced documents stay in the postings until a force merge, but they
leave the scoring statistics immediately: document count, average length and each term's document
frequency are kept over live documents only, so churn does not skew ranking. (Lucene counts
deleted documents until segments merge; this index can afford exact statistics because it is a
single in-memory structure.)

Hybrid requests run both retrievers under the same filter bitset and fuse with:
- **RRF** (default): `Σ 1/(c + rank)`. Rank-based, so it needs no score calibration. This is what
  Elasticsearch's `rrf` retriever does.
- **Linear**: weighted sum of min-max normalized scores. Better when you know one retriever is
  stronger and its scores are informative.

## 5. Writes, updates and deletes

Documents are immutable once indexed, as in Lucene. An update indexes a new ordinal, then atomically
(`ConcurrentHashMap.compute`) repoints the id and tombstones the old ordinal. Deletes only tombstone.
Searches fold tombstones into the filter bitset. `_forcemerge` rebuilds every structure from live
documents. That reclaims space, and it restores graph quality after heavy deletes, because
tombstoned nodes still occupy neighbour slots.

During an in-flight update both ordinals can briefly be live, so result materialization
de-duplicates by id. Visibility is near-real-time: a document is searchable once `index()`
returns, with no refresh interval.

**Ordering concurrent writes to one id.** Writes run concurrently, and each one is two steps:
append to the WAL, then apply in memory. Without coordination, two writes to the same id can be
logged in one order and applied in the other, so readers see one version and a restart recovers
another. Every write therefore takes a **sequence number** from the WAL, assigned inside the
log's append lock so that sequence order is log order. Each id remembers the sequence number of
the write that last changed it, and a write only takes effect if its number is larger. A stale
update still gets an ordinal (allocated before the comparison) but is tombstoned at once; a
stale delete is a no-op. Deletes leave a small tombstone entry so that an older update arriving
late cannot resurrect the document. Flush and force merge drop those entries, because they hold
the write lock and no write can be in flight. This is the same idea as Elasticsearch's per-document
`_seq_no`. `SearchIndexTest.aStalledEarlierWriteCannotOverwriteALaterOne` uses a test hook to
stall a writer between the two steps; it fails on the previous code and passes now. The same
mechanism lets `_bulk` apply every operation in parallel even when one id appears several times.

## 6. Durability

### 6.1 Write-ahead log
Record framing is `[len][crc32c][op][payload]`. Payloads use a binary codec (raw IEEE-754 floats
for vectors, about 3× smaller and much faster to parse than JSON arrays).

- `durability: request` (default) fsyncs before acknowledging, using **group commit**: writers
  append under a short lock, then wait for an fsync covering their offset. One fsync covers every
  record written before it started, so concurrent writers share fsyncs
  (`StorageTest.groupCommitSharesFsyncsAcrossConcurrentWriters`). `_bulk` writes a whole batch
  with one fsync.
- `durability: async` fsyncs every second (bounded data loss window, higher throughput). This
  mirrors Elasticsearch's translog settings.
- On replay, a damaged **tail** (the last record is cut short or fails its checksum, as when the
  process dies mid-write) is logged and truncated, and recovery continues; under `request`
  durability those writes were never acknowledged.
- No length field is trusted. A record longer than 256 MiB (`MAX_RECORD_BYTES`) is never
  written and is treated as damage on replay. Document decoding checks every length against the
  bytes actually left before it allocates, so a corrupt length fails fast instead of allocating
  gigabytes.
- A damaged record **followed by intact records** is corruption of acknowledged data, and
  truncating there would silently drop every later write. Replay scans past the damage for an
  intact record (length, bounds and CRC32C all valid). If it finds one, it refuses to open the
  index with `CorruptedLogException`, leaving the file untouched and naming the offset. An
  operator can restore from a backup, or start with `-Dvse.wal.truncateCorrupted=true` to accept
  the loss explicitly. The scan covers at most 64 MiB; a longer tail with nothing intact in it is
  also treated as corruption, since a single torn write is never that long. One false alarm is
  possible: if the OS persisted a later page of an unsynced batch before an earlier one, a crash
  can look like mid-log corruption. Those writes were not acknowledged, so the opt-in flag is
  safe in that case.

### 6.2 Snapshots
`_flush` (and a background task when the WAL exceeds `--flush-threshold-mb`) writes all live
documents to `snapshot.bin.tmp`, fsyncs it, atomically renames it over `snapshot.bin`, fsyncs the
directory, then truncates the WAL. A crash at any point leaves either the old or the new snapshot
intact. A CRC32C trailer detects corruption.

- **Interrupted snapshot.** A leftover `snapshot.bin.tmp` was never renamed, so the previous
  snapshot plus the WAL still hold everything. Recovery deletes the leftover file.
- **Crash between the rename and the WAL truncation.** The new snapshot already contains the
  effect of every logged operation, and replaying a complete suffix of history on top of its own
  result is idempotent per id: the last logged operation for an id equals the snapshot's state for
  it. `StorageReliabilityTest.crashBetweenSnapshotRenameAndLogTruncationReplaysToTheSameState`
  checks this.
- **Corrupted snapshot.** Recovery refuses the index with `CorruptedSnapshotException` and never
  falls back to an empty index. The engine keeps serving its other indices, reports this one as
  unavailable (`503`, health `red`), and modifies neither of its files. The name cannot be reused
  or deleted through the API until an operator restores or removes the files.

### 6.2a Process-level guarantees

- `node.lock` in the data directory is held with an OS file lock. A second process opening the
  same directory fails at startup instead of interleaving WAL records.
- Below `--disk-min-free-mb` (default 512) of free space, new documents are refused with `507`.
  Reads, searches and deletes continue, and the block lifts by itself once space is freed.
- `CrashRecoveryTest` kills a writing process with SIGKILL at random points across five
  rounds, including mid-flush and mid-force-merge, and checks every acknowledged operation.
  SIGKILL does not lose the OS page cache, so this test covers process crashes, not power loss.
  Power loss is covered by the fsync discipline above and is not exercised by an automated test.

### 6.3 Recovery and its trade-off
Recovery loads the snapshot, rebuilds the indices **in parallel**, then replays the WAL in order.
We persist documents rather than graph files: it keeps the on-disk format trivial and
version-independent, at the cost of rebuild time on restart (seconds for 100k vectors).
**Future work:** persist HNSW layers and IVF codebooks as immutable segment files
(mmap-friendly, like Lucene), so restart becomes O(read) and quantized indices can serve from
disk.

## 7. API

Elasticsearch-compatible where it matters for muscle memory: `PUT /{index}`, `_doc`, `_bulk`
(NDJSON), `_search` with `knn` (`query_vector`, `k`, `num_candidates`, `filter`), `query.match`,
`rank.rrf`, ES-shaped errors (`{"error": {"type", "reason"}, "status"}`), plus `profile: true`
returning the chosen ANN strategy and vectors scored. `hits.total` counts documents that
matched (every live document containing a query term, after filters; for kNN the `k` neighbours
found, as Elasticsearch reports; for hybrid the union), not the number returned. The same server hosts the web console
(`/_ui/`), benchmark jobs (`/_bench`, run one at a time on a background thread with server-side
size limits) and the HNSW explorer (`/_viz/hnsw/*`, which records a `SearchTrace` callback of
every node scored or passed through). HTTP uses the JDK server with **one virtual
thread per request**, so requests blocking on fsync or the maintenance lock never starve a fixed
pool. The server turns on `TCP_NODELAY` (`sun.net.httpserver.nodelay`): with Nagle's algorithm on,
a response written in two segments waits for the client's delayed ACK, which added ~40 ms to
every keep-alive request (measured; `HttpApiTest.keepAliveSearchesAreNotDelayedByNagle`).

### 7.1 Security and limits

Authentication and authorization happen in `HttpApi.route` before any index lookup. Each route
maps to one permission (`read`, `write`, `manage`, `bench`), and a key's index patterns are
checked against the path's index, so a key cannot learn which other indices exist. Resource
limits are per process (`Limits`):
- semaphores with bounded queue waits for searches and writes
- token buckets per client for expensive operations and, in the demo profile, all requests
- an after-GC heap circuit breaker that pauses writes but keeps reads and deletes
- caps on request size, result windows and construction parameters

See [SECURITY.md](SECURITY.md) and [OPERATIONS.md](OPERATIONS.md#resource-limits).

### 7.2 Observability

The request lifecycle in `HttpApi.handle`:
1. Assign or accept a request id and bind it to the serving thread (`Logging`).
2. Route and map exceptions to Elasticsearch-shaped errors; a 500 carries only the id.
3. Record a latency observation in a fixed-bucket histogram per **route class** (`Metrics`).
   Classes, not raw paths, keep label cardinality bounded.
4. Optionally write an access-log line.

`/_metrics` renders the counters plus JVM, disk and per-index gauges (WAL size, snapshot count,
failures and age) in Prometheus text format. Readiness (`/_health/ready`) is separate from
liveness (`/_health/live`), so an orchestrator can drain a node (on shutdown, or while an index
is unavailable) without restarting it.

## 8. Testing and evaluation

- Unit and integration tests (`mvn verify`), including:
  - numerical kernels against naive implementations
  - recall floors per similarity and index type
  - concurrency: parallel build with interleaved search, parallel writers and readers
  - crash recovery: WAL replay, torn tails, corrupted bytes, snapshot CRC, and a SIGKILLed
    child JVM over several rounds
  - a brute-force reference for every metadata filter through updates, deletes, flushes and
    restarts
  - authorization route by route
  - resource limits, and the HTTP API end to end
- `io.vse.bench.ReportBench` / `ReportValidator`: the machine-readable report CI gates on
  (recall@1/10/100 against exact top-100 ground truth, latency percentiles, working set, heap,
  GC share) and the planner validation matrix. Recall is gated; QPS is advisory.
- `io.vse.bench.Benchmark`: recall@k, QPS, p50/p99, *vectors scored per query* (a
  hardware-independent cost metric) and resident memory, over synthetic clustered data or real
  `.fvecs` sets (SIFT1M, GIST1M). Each configuration is warmed up on the same thread pool it is
  measured on (at least 200 ms) and then timed for at least 400 ms, so a fresh index is not
  billed for JIT and heap warm-up. The CLI and the web console's benchmark lab share one runner
  (`BenchmarkRunner`).
- `io.vse.es.EsCompare` indexes identical data into Elasticsearch (`hnsw`, `int8_hnsw`,
  `bbq_hnsw`, …) and, with `--vse`, into a running vse server through the same HTTP client and
  requests, so latencies are comparable. CI runs it against an ES service container.

## 9. Path to distribution (*future work*)

`SearchIndex` is intentionally shard-shaped: one WAL, one snapshot, one ordinal space. Scaling out
follows the Elasticsearch model:
1. **Sharding**: route by `hash(_id) % shards`; a coordinator fans kNN out to every shard with
   `k` and `num_candidates`, then merges top-k. RRF is applied after the merge.
2. **Replication**: ship WAL records to replicas (operation-based, like the ES translog). The
   per-record CRC and sequence of ops already give at-least-once replay semantics.
3. **Recovery**: snapshot file copy + WAL tail replay, the same code path as crash recovery.

## 10. Alternatives considered

| decision | alternative | why not (yet) |
|---|---|---|
| per-list monitors in HNSW | global RW lock | serializes ingest; measured multi-core build speed-up is the point |
| materialized filter bitsets | lazy per-doc predicates | cardinality must be known to plan; bitset AND/OR is cheap |
| rebuild graph on recovery | persist graph | simpler, version-proof format; revisit with segment files (§6.3) |
| JDK HttpServer + virtual threads | Netty / Jetty | zero dependencies, adequate for the target throughput |
| scalar loop kernels | Panama Vector API | still incubating in JDK 21 and needs `--add-modules`. Kernels are isolated in `VectorUtil`, so swapping is a one-file change |

## 11. Open questions

- Should `AUTO` thresholds adapt per index from observed profiles? The v0.2 planner matrix
  ([BENCHMARKS.md](BENCHMARKS.md)) shows where the static `exact_cost_ratio × ef × m` rule
  loses throughput.
- A wall-clock budget per search (today a search is bounded by `num_candidates` and index size,
  not time).
- Is it worth a `keep_pruned_connections` option for HNSW on highly clustered data? (Connectivity
  is ≥ 0.9999 in benchmarks; `_forcemerge` rebuilds the graph.)
- Asymmetric SQ for HNSW (int8 graph + float rescoring), as in ES `int8_hnsw`.
