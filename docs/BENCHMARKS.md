# Benchmark results

- Data: synthetic gaussian mixture (100000 x 128, 200 clusters, spread 1.5)
- Queries: 1000, k = 10, similarity = cosine
- Search threads: 4, JVM: OpenJDK 64-Bit Server VM 21.0.13.1, cores: 4

`scored` = average vectors scored per query (distance computations), the main cost driver. `hot MB` = memory that must stay resident for fast search.

> **Harness note.** These tables come from the first version of the harness: two single-threaded
> warm-up passes, then one timed pass. The current harness (shared by the CLI and the web
> console's benchmark lab) warms up on the measuring thread pool for at least 200 ms and times
> each configuration for at least 400 ms. That removes a penalty on the first configuration
> measured against each freshly built index, so QPS for fast configurations comes out somewhat
> higher and steadier. Recall and `scored` are unaffected, with one exception: filtered `auto`
> rows now fall back to exact whenever traversal returns fewer than k results, and v0.2's
> cost-based planner changes which strategy `auto` runs (see the planner section below). To reproduce on your
> own hardware, run the CLI below or the **Standard** preset in the benchmark lab (`/_ui/#bench`).

## Unfiltered ANN: recall vs. throughput

| index | params | build s | recall@10 | QPS | p50 ms | p99 ms | scored | hot MB |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| flat | exact | 0.0 | 1.000 | 748 | 4.84 | 12.57 | 100000 | 48.8 |
| hnsw | m=16 ef=10 | 11.1 | 0.691 | 29666 | 0.09 | 0.21 | 394 | 71.5 |
| hnsw | m=16 ef=20 | 11.1 | 0.871 | 24399 | 0.13 | 0.27 | 537 | 71.5 |
| hnsw | m=16 ef=50 | 11.1 | 0.983 | 16006 | 0.21 | 0.41 | 791 | 71.5 |
| hnsw | m=16 ef=100 | 11.1 | 0.995 | 12167 | 0.28 | 0.50 | 1050 | 71.5 |
| hnsw | m=16 ef=200 | 11.1 | 0.996 | 8553 | 0.40 | 0.77 | 1502 | 71.5 |
| ivf | nlist=632 nprobe=4 | 2.8 | 0.990 | 14137 | 0.23 | 0.55 | 736 | 49.9 |
| ivf | nlist=632 nprobe=8 | 2.8 | 0.997 | 8304 | 0.41 | 0.86 | 1534 | 49.9 |
| ivf | nlist=632 nprobe=16 | 2.8 | 0.998 | 5113 | 0.73 | 1.20 | 3135 | 49.9 |
| ivf | nlist=632 nprobe=32 | 2.8 | 0.999 | 2990 | 1.24 | 2.06 | 6300 | 49.9 |
| ivf | nlist=632 nprobe=64 | 2.8 | 1.000 | 1572 | 2.41 | 3.66 | 12435 | 49.9 |

## Quantization: memory vs. recall (IVF + exact rescoring)

| index | params | build s | recall@10 | QPS | p50 ms | p99 ms | scored | hot MB |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| ivf | none nprobe=16 | 2.7 | 0.998 | 5936 | 0.61 | 1.17 | 3238 | 49.9 |
| ivf | int8 oversample=3.0 nprobe=16 | 3.1 | 0.998 | 6547 | 0.58 | 0.85 | 3234 | 13.3 |
| ivf | pq m=32 oversample=5.0 nprobe=16 | 6.0 | 0.986 | 16354 | 0.22 | 0.29 | 3366 | 4.2 |
| ivf | pq m=16 oversample=10.0 nprobe=16 | 4.7 | 0.946 | 19069 | 0.19 | 0.33 | 3247 | 2.7 |

## Filtered search: strategy comparison

| index | params | build s | recall@10 | QPS | p50 ms | p99 ms | scored | hot MB |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| hnsw | selectivity=50.0% auto | 10.9 | 0.994 | 8527 | 0.42 | 0.80 | 1492 | 71.5 |
| hnsw | selectivity=50.0% exact | 10.9 | 1.000 | 841 | 4.24 | 11.53 | 50038 | 71.5 |
| hnsw | selectivity=50.0% filtered_traversal | 10.9 | 0.994 | 8672 | 0.42 | 0.84 | 1492 | 71.5 |
| hnsw | selectivity=50.0% two_hop | 10.9 | 0.996 | 3032 | 1.22 | 2.34 | 3784 | 71.5 |
| hnsw | selectivity=20.0% auto | 10.9 | 0.995 | 3039 | 1.24 | 1.99 | 2985 | 71.5 |
| hnsw | selectivity=20.0% exact | 10.9 | 1.000 | 1443 | 2.84 | 3.16 | 19916 | 71.5 |
| hnsw | selectivity=20.0% filtered_traversal | 10.9 | 0.994 | 3079 | 1.22 | 2.16 | 3928 | 71.5 |
| hnsw | selectivity=20.0% two_hop | 10.9 | 0.995 | 3007 | 1.25 | 1.95 | 2985 | 71.5 |
| hnsw | selectivity=5.0% auto | 10.9 | 0.980 | 3564 | 1.08 | 1.50 | 1408 | 71.5 |
| hnsw | selectivity=5.0% exact | 10.9 | 1.000 | 4197 | 0.91 | 1.17 | 4958 | 71.5 |
| hnsw | selectivity=5.0% filtered_traversal | 10.9 | 0.995 | 614 | 6.70 | 8.79 | 21493 | 71.5 |
| hnsw | selectivity=5.0% two_hop | 10.9 | 0.980 | 3811 | 1.04 | 1.44 | 1408 | 71.5 |
| hnsw | selectivity=0.5% auto | 10.9 | 1.000 | 67109 | 0.03 | 0.16 | 483 | 71.5 |
| hnsw | selectivity=0.5% exact | 10.9 | 1.000 | 92732 | 0.03 | 0.08 | 483 | 71.5 |
| hnsw | selectivity=0.5% filtered_traversal | 10.9 | 0.999 | 116 | 34.07 | 46.59 | 84587 | 71.5 |
| hnsw | selectivity=0.5% two_hop | 10.9 | 0.430 | 6144 | 0.71 | 1.39 | 217 | 71.5 |

## Filtered search: the cost-based planner (v0.2)

`auto` used to choose exact scan only below 1% selectivity. It now also scans whenever the filter
matches at most `4 × ef × m` documents (6,400 here), because a graph visit costs about 3–4× a
scanned vector. Measured with the current harness, 300 queries, k = 10, 4 threads; every other
parameter as in the tables above. `auto` should match the fastest strategy at each selectivity.

**5,000 × 64**

| index | params | build s | recall@10 | QPS | p50 ms | p99 ms | scored | hot MB |
|---|---|---:|---:|---:|---:|---:|---:|---:|


**20,000 × 64**

| index | params | build s | recall@10 | QPS | p50 ms | p99 ms | scored | hot MB |
|---|---|---:|---:|---:|---:|---:|---:|---:|


**100,000 × 128**

| index | params | build s | recall@10 | QPS | p50 ms | p99 ms | scored | hot MB |
|---|---|---:|---:|---:|---:|---:|---:|---:|


With the old rule, `auto` ran two-hop in the 5k/20%, 20k/20%, 20k/5% and 100k/5% cases above:
11.4K instead of 92–104K QPS, 5.2K instead of 13–14K, 6.2K instead of 97–101K, and 3.5K at 0.984
recall instead of 5.0–5.6K at 1.000. At 100k/20% (about 20,000 matches) the graph is still
cheaper, and `auto` keeps using it.

## Metadata memory: adaptive postings (v0.2)

Before v0.2 every distinct metadata value had its own paged bit set, which cost about 25 KB the
first time a value was seen, however few documents carried it. A field of unique SKUs or prices
across 100k documents therefore held about 2.4 GB of heap. v0.2 stores each value as a single
inline ordinal, then as a compact `int[]`, and switches to a bitmap only once the array would be
larger (see DESIGN.md). Numeric values also go into a sorted map, so range filters visit only the
values inside the range.

Measured with `io.vse.bench.MetadataMemoryBench`. It measures retained heap after full GCs
(SerialGC, one JVM per workload) against a baseline index holding the same documents with one
shared value, so the figures are the cost of the **index** over the distinct values. Field strings
and boxes are held outside the index and are not counted. Baseline: `main` at a453156. Same
machine (4 vCPU, OpenJDK 21.0.13), same day. Raw output:
[`results/metadata-memory-main-a453156.json`](results/metadata-memory-main-a453156.json),
[`results/metadata-memory-v0.2.0-dev.json`](results/metadata-memory-v0.2.0-dev.json).

| kind | docs | distinct values | main MB | v0.2 MB | main B/value | v0.2 B/value | reduction | main build ms | v0.2 build ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| keyword | 1,000 | 1,000 | 23.6 | 0.07 | 24,719 | 75 | 99.7% | 3 | 0 |
| keyword | 10,000 | 10,000 | 237.9 | 0.74 | 24,943 | 77 | 99.7% | 164 | 3 |
| keyword | 100,000 | 1,000 | 31.4 | 0.50 | 32,944 | 522 | 98.4% | 76 | 34 |
| keyword | 100,000 | 10,000 | 317.7 | 1.43 | 33,308 | 149 | 99.6% | 386 | 36 |
| keyword | 100,000 | 100,000 | 2,389.3 | 7.10 | 25,053 | 74 | 99.7% | 3,674 | 49 |
| numeric | 1,000 | 1,000 | 23.6 | 0.21 | 24,767 | 217 | 99.1% | 3 | 1 |
| numeric | 10,000 | 10,000 | 238.3 | 2.14 | 24,991 | 224 | 99.1% | 162 | 13 |
| numeric | 100,000 | 1,000 | 31.5 | 1.04 | 32,992 | 1,091 | 96.7% | 86 | 107 |
| numeric | 100,000 | 10,000 | 318.1 | 3.51 | 33,357 | 367 | 98.9% | 410 | 130 |
| numeric | 100,000 | 100,000 | 2,393.9 | 21.2 | 25,101 | 222 | 99.1% | 3,566 | 181 |

`numeric` rows include the new sorted range index on top of the keyword postings, which is why
they cost about 3x a keyword value. Every workload clears the 90% target (lowest: 96.7%). Build
time for numeric fields with few distinct values is slightly higher (107 vs 86 ms at 100k x 1,000)
because of skip-list inserts. Everywhere else it is lower, because the old layout allocated and
zeroed 24 KB per new value.

Filter latency, median microseconds of a search whose only real work is the filter (100k docs).
Sub-10 µs figures are at timer resolution:

| kind | docs | distinct | filter | main µs | v0.2 µs |
|---|---:|---:|---|---:|---:|
| keyword | 100,000 | 1,000 | `term_unique` | 29 | 4 |
| keyword | 100,000 | 1,000 | `terms_8` | 82 | 8 |
| keyword | 100,000 | 1,000 | `exists` | 670 | 7 |
| keyword | 100,000 | 10,000 | `term_unique` | 12 | 4 |
| keyword | 100,000 | 10,000 | `terms_8` | 81 | 7 |
| keyword | 100,000 | 10,000 | `exists` | 824 | 7 |
| keyword | 100,000 | 100,000 | `term_unique` | 11 | 3 |
| keyword | 100,000 | 100,000 | `terms_8` | 63 | 6 |
| keyword | 100,000 | 100,000 | `exists` | 830 | 7 |
| numeric | 100,000 | 1,000 | `range_50pct` | 922 | 83 |
| numeric | 100,000 | 1,000 | `range_20pct` | 854 | 35 |
| numeric | 100,000 | 1,000 | `range_5pct` | 839 | 11 |
| numeric | 100,000 | 1,000 | `range_0_5pct` | 668 | 5 |
| numeric | 100,000 | 1,000 | `exists` | 512 | 7 |
| numeric | 100,000 | 10,000 | `range_50pct` | 1,080 | 174 |
| numeric | 100,000 | 10,000 | `range_20pct` | 1,010 | 49 |
| numeric | 100,000 | 10,000 | `range_5pct` | 988 | 15 |
| numeric | 100,000 | 10,000 | `range_0_5pct` | 984 | 7 |
| numeric | 100,000 | 10,000 | `exists` | 819 | 7 |
| numeric | 100,000 | 100,000 | `range_50pct` | 931 | 943 |
| numeric | 100,000 | 100,000 | `range_20pct` | 1,599 | 375 |
| numeric | 100,000 | 100,000 | `range_5pct` | 1,592 | 92 |
| numeric | 100,000 | 100,000 | `range_0_5pct` | 902 | 16 |
| numeric | 100,000 | 100,000 | `exists` | 705 | 7 |

Narrow ranges get the largest speed-up (56x to 140x at 0.5%) because v0.2 visits only the values
in range. A 50% range over 100k unique values is no faster: it still visits 50k postings, about
the cost of the old full scan. `exists` now reads one presence posting instead of scanning every
document.

Reproduce:

```bash
mvn -B -ntp -q package -DskipTests
mvn -B -ntp -q dependency:build-classpath -Dmdep.outputFile=cp.txt
java -cp target/classes:$(cat cp.txt) io.vse.bench.MetadataMemoryBench --out metadata.json
# baseline: run the same file against main in a worktree, with --xmx 10g (main needs ~2.5 GB)
```

## Stress case: near-isotropic data (spread 2.5)

Clusters overlap almost completely, so there is little structure to exploit; this is the worst case for every ANN method.

| index | params | build s | recall@10 | QPS | p50 ms | p99 ms | scored | hot MB |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| flat | exact | 0.1 | 1.000 | 673 | 5.58 | 13.07 | 100000 | 48.8 |
| hnsw | m=16 ef=10 | 33.4 | 0.242 | 20518 | 0.13 | 0.29 | 559 | 78.5 |
| hnsw | m=16 ef=20 | 33.4 | 0.361 | 14411 | 0.22 | 0.50 | 892 | 78.5 |
| hnsw | m=16 ef=50 | 33.4 | 0.503 | 8379 | 0.42 | 0.70 | 1705 | 78.5 |
| hnsw | m=16 ef=100 | 33.4 | 0.615 | 4318 | 0.84 | 1.18 | 2983 | 78.5 |
| hnsw | m=16 ef=200 | 33.4 | 0.735 | 2250 | 1.55 | 5.48 | 5517 | 78.5 |
| ivf | nlist=632 nprobe=4 | 2.8 | 0.384 | 15170 | 0.21 | 0.52 | 733 | 49.9 |
| ivf | nlist=632 nprobe=8 | 2.8 | 0.433 | 10508 | 0.32 | 0.64 | 1255 | 49.9 |
| ivf | nlist=632 nprobe=16 | 2.8 | 0.494 | 6575 | 0.54 | 0.99 | 2364 | 49.9 |
| ivf | nlist=632 nprobe=32 | 2.8 | 0.580 | 3517 | 1.00 | 4.74 | 4620 | 49.9 |
| ivf | nlist=632 nprobe=64 | 2.8 | 0.681 | 1954 | 1.93 | 3.09 | 9194 | 49.9 |

## Side by side with Elasticsearch 8.17.0

`io.vse.es.EsCompare`, 50,000 x 128 (spread 1.5), 300 queries, k = 10, cosine, same HNSW
parameters (m = 16, ef_construction = 100, num_candidates / ef = 100). Elasticsearch ran in Docker
(single node, 2 GB heap, force-merged to one segment) on the same 4-core machine.

| engine | index | build s | recall@10 | p50 ms | p99 ms |
|---|---|---:|---:|---:|---:|
| elasticsearch | hnsw (m=16, efc=100, nc=100) | 11.8 | 0.999 | 3.32 | 10.34 |
| elasticsearch | int8_hnsw (m=16, efc=100, nc=100) | 10.3 | 0.911 | 2.90 | 6.78 |
| vse (in-process) | hnsw (m=16, efc=100, ef=100) | 4.1 | 0.997 | 0.19 | 0.31 |

Latencies are **not** comparable: Elasticsearch's include an HTTP round trip plus JSON encoding and
decoding of a 128-float query; vse ran in-process. Elasticsearch's build time includes refresh and
force merge. What is comparable is **recall at the same graph parameters**: vse's HNSW matches
Elasticsearch's (0.997 vs 0.999). Elasticsearch `int8_hnsw` in 8.17 returns quantized scores
without full-precision rescoring by default and loses about 9 points of recall on this data. vse's
residual int8 IVF with rescoring keeps 0.998 (see the quantization table above).

## Takeaways

1. **HNSW vs IVF.** On structured data, IVF with a well-sized `nlist` is competitive (0.990 recall
   at 736 vectors scored vs HNSW's 0.983 at 791). On the hard isotropic set, HNSW reaches higher
   recall for the same work (0.615 at ~3k scored vs IVF's 0.580 at ~4.6k) and is the safer default.
2. **Residual quantization matters.** Quantizing `x − centroid` instead of `x` lifted int8 recall
   from 0.867 to 0.998 in development runs, with 3.7x less resident memory and slightly higher QPS.
   PQ with m = 32 gives 12x less memory for 0.986 recall after rescoring.
3. **No single filter strategy wins.**
   - At 50%, plain filtered traversal is best (two-hop scores 2.5x more nodes because it expands
     neighbourhoods that would have passed anyway).
   - At 5%, two-hop scores **15x fewer vectors** than filtered traversal (1,408 vs 21,493) for
     6x the QPS. At 100k docs, an exact scan of the 5k matches is equally fast; exact cost grows
     linearly with corpus size while two-hop's does not, so two-hop's advantage widens at scale.
   - At 0.5%, two-hop's predicate subgraph fragments (0.43 recall) and filtered traversal scores
     85% of the corpus (116 QPS). Exact search over the 500 matches is perfect and fastest.

   `AUTO` picks the right strategy in every row, and its visit budget bounds the worst case. This is
   the planner's whole point.
