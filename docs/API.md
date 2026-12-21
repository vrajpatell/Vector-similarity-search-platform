# REST API reference

vse serves an Elasticsearch-shaped subset of the REST API on port 9400. Requests and responses are
JSON (`_bulk` takes NDJSON, `/_metrics` returns Prometheus text). Errors look like
Elasticsearch's: `{"error": {"type": "...", "reason": "..."}, "status": 400}`.

Every response carries `X-Request-Id`: the caller's value when it is 1–128 characters from
`A-Z a-z 0-9 . _ : -`, otherwise a generated one. Quote it when reporting a problem; the server
log lines for that request carry the same id.

Authentication, when enabled, is `Authorization: Bearer <key>` (see [SECURITY.md](SECURITY.md)).
The **permission** column below says what a key needs; public routes need no key.

## Cluster and observability

| method and path | permission | description |
|---|---|---|
| `GET /` | public | name, `version.number`, tagline (browsers are redirected to `/_ui/`) |
| `GET /_health` | public | `green` / `yellow` (writes blocked by disk) / `red` (503: an index is unavailable), counts only |
| `GET /_health/live` | public | 200 while the process serves HTTP. Use as a liveness probe |
| `GET /_health/ready` | public | 200 when the node should receive traffic; 503 while draining or when an index failed to open |
| `GET /_metrics` | read | Prometheus metrics (see below); only indices the key may read |
| `GET /_stats` | read | per-index stats plus `node.memory`, `node.disk`, `node.unavailable_indices` |
| `GET /_cat/indices` | read | one row per visible index |
| `GET /_security/_authenticate` | read | the caller's name, mode, permissions and index patterns |

## Indices

| method and path | permission | description |
|---|---|---|
| `PUT /{index}` | manage | create; body is the settings below |
| `GET` / `HEAD /{index}` | read | settings and stats |
| `DELETE /{index}` | manage | delete the index and its files |
| `GET /{index}/_stats` | read | docs, vectors, text, metadata, operations, translog, snapshot |
| `GET /{index}/_count` | read | live document count |
| `POST /{index}/_flush` | write | write a snapshot and truncate the WAL |
| `POST /{index}/_forcemerge` | manage | drop deleted documents and rebuild the vector index (one at a time per node) |

Index names: 1–100 characters from lowercase letters, digits, `-`, `_` and `.`, starting with a
letter or digit. Names containing `.staging-` are reserved for staging indices.

### Settings

```json
{
  "dims": 384,
  "similarity": "cosine",
  "durability": "request",
  "index": {
    "type": "hnsw",
    "m": 16, "ef_construction": 100,
    "exact_selectivity": 0.01, "two_hop_selectivity": 0.30, "exact_cost_ratio": 4.0
  }
}
```

- `similarity`: `cosine` (default), `dot_product`, `l2_norm`.
- `durability`: `request` (default; fsynced before the response, with group commit) or `async`
  (fsynced about every second; a crash can lose the last second of acknowledged writes).
- `index.type`: `hnsw` (default), `ivf` or `flat`.
  - IVF: `nlist` (256), `nprobe` (16), `quantization` (`none`, `int8`, `pq`), `pq_m`,
    `training_threshold`, `oversample` (3.0), `kmeans_iterations` (10).
- `exact_cost_ratio: 0` restores the 0.1 filter planner.
- Servers cap `m`, `ef_construction` and `nlist` (see [OPERATIONS.md](OPERATIONS.md#resource-limits)).

## Documents

| method and path | permission | description |
|---|---|---|
| `PUT /{index}/_doc/{id}` | write | index or replace; 201 created, 200 replaced |
| `POST /{index}/_doc` | write | index with a generated id |
| `GET /{index}/_doc/{id}` | read | `{"_id", "found", "_source"}`; 404 when missing |
| `DELETE /{index}/_doc/{id}` | write | 200, or 404 when missing |
| `POST /{index}/_bulk` | write | NDJSON `index` / `create` / `delete` actions |

A document is `{"vector": [...], "text": "...", <metadata fields>}`; each part is optional, but
`vector` must have `dims` finite numbers. Metadata values are strings, booleans, finite numbers or
arrays of them; `NaN` and infinities are rejected.

`_bulk` returns 200 with per-item status. A malformed line or an action whose `_index` differs
from the path rejects the whole request with 400 before anything is applied. Requests larger than
the server's `maxBulkOps` get 413.

Writes return **507** `insufficient_storage_exception` while free disk space is below the
watermark (deletes still succeed).

## Search

`POST /{index}/_search` (read):

```json
{
  "knn": {
    "query_vector": [0.1, 0.2, 0.3], "k": 10, "num_candidates": 100,
    "nprobe": 16, "oversample": 3.0, "filter_strategy": "auto",
    "filter": {"term": {"category": "shoes"}}
  },
  "query": {"match": {"text": "waterproof trail"}},
  "filter": {"range": {"price": {"lt": 100}}},
  "rank": {"rrf": {"rank_constant": 60, "rank_window_size": 100}},
  "size": 10,
  "_source": true,
  "profile": true
}
```

- `knn`, `query`, or both (hybrid). With both, `rank` chooses the fusion: `rrf` (default) or
  `linear` (`vector_weight`, `text_weight`, `rank_window_size`).
- `filter_strategy`: `auto` (cost-based planner), `exact`, `filtered_traversal`, `two_hop`.
- Filters (in `filter` at the top level or inside `knn`; both apply):
  - `{"term": {"field": value}}`, `{"terms": {"field": [v1, v2]}}`
  - `{"range": {"field": {"gte"|"gt"|"lte"|"lt": n}}}` (numeric)
  - `{"exists": {"field": "name"}}`
  - `{"bool": {"must"|"filter"|"should"|"must_not": [...]}}`; an array means `must`
- `profile: true` adds the strategy the planner chose and timings.
- Servers cap `size`, `k`, `num_candidates` and the fusion window (400 above the cap).

## Backups

| method and path | permission | description |
|---|---|---|
| `GET /_backup` | manage | list backups in `--backup-dir` |
| `PUT /_backup/{name}` | manage | back up `{"indices": [...]}` (default: every index the key manages) |
| `GET /_backup/{name}` | manage | verify checksums; 422 `invalid_backup_exception` when damaged |
| `POST /_backup/{name}/_restore` | manage | `{"index": "a", "as": "a-restored"}`; never overwrites |

See [OPERATIONS.md](OPERATIONS.md#backups) for the format and the offline tool.

## Console, benchmarks and demo

| method and path | permission | description |
|---|---|---|
| `GET /_ui/` | public | web console (static files; the console sends the API key itself) |
| `POST /_bench` | bench | start a benchmark job; one at a time (409 otherwise) |
| `GET /_bench`, `GET /_bench/{id}` | bench | jobs, and one job's progress and rows |
| `DELETE /_bench/{id}` | bench | cancel |
| `GET /_bench/_defaults` | bench | default spec and the server's limits |
| `POST /_viz/hnsw/build` | bench | build a 2-D graph for the explorer (counts as expensive) |
| `POST /_viz/hnsw/search` | bench | traced search on that graph |
| `POST /_demo/products` | manage | load a synthetic catalogue: `{"index", "n", "dims", "type", "replace"}`; 409 if the index exists and `replace` is not true |

## Status codes

| status | type | when |
|---|---|---|
| 400 | `illegal_argument_exception`, `parse_exception`, `resource_already_exists_exception` | invalid request |
| 401 | `security_exception` | missing or unknown key (`WWW-Authenticate: Bearer`) |
| 403 | `security_exception`, `read_only_exception` | key lacks the permission or index |
| 404 | `index_not_found_exception` | no such index or document |
| 409 | `illegal_state_exception` | conflicting state (benchmark running, demo index exists) |
| 413 | `content_too_long_exception` | body or bulk too large |
| 422 | `invalid_backup_exception` | backup fails verification |
| 429 | `es_rejected_execution_exception`, `rate_limited_exception`, `circuit_breaking_exception` | queue full, rate limit, heap breaker; `Retry-After` is set |
| 500 | `internal_server_error` | a bug; the body has the request id, the log has the details |
| 503 | `index_unavailable_exception` | the index failed to open; its files are untouched |
| 507 | `insufficient_storage_exception` | free disk below the watermark |

## Metrics

`GET /_metrics` (Prometheus text format 0.0.4). Label sets are bounded: route and status classes,
rejection types, collector names and index names.

| metric | type | labels |
|---|---|---|
| `vse_build_info` | gauge | `version` |
| `vse_uptime_seconds`, `vse_ready` | gauge | |
| `vse_http_requests_total` | counter | `route`, `status` (`2xx`...) |
| `vse_http_request_duration_seconds` | histogram | `route` |
| `vse_http_rejections_total` | counter | `type` |
| `vse_jvm_heap_used_bytes`, `_committed_bytes`, `_max_bytes`, `vse_jvm_threads` | gauge | |
| `vse_jvm_gc_collections_total`, `vse_jvm_gc_seconds_total` | counter | `gc` |
| `vse_disk_free_bytes`, `vse_disk_writes_blocked`, `vse_indices_unavailable` | gauge | |
| `vse_index_docs`, `vse_index_deleted_docs` | gauge | `index` |
| `vse_index_vector_working_set_bytes`, `vse_index_vector_raw_bytes`, `vse_index_metadata_bytes` | gauge | `index` |
| `vse_index_operations_{index,delete,search}_total` | counter | `index` |
| `vse_wal_size_bytes` | gauge | `index` |
| `vse_wal_fsyncs_total` | counter | `index` |
| `vse_snapshot_total`, `vse_snapshot_failures_total` | counter | `index` |
| `vse_snapshot_size_bytes`, `vse_snapshot_last_duration_seconds`, `vse_snapshot_last_success_timestamp_seconds` | gauge | `index` |

Route classes: `search`, `doc_write`, `doc_read`, `bulk`, `bench`, `admin`, `backup`,
`observability`, `ui`, `other`. Throughput is `rate(vse_http_requests_total[1m])`.
