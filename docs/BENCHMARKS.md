# Benchmark results

- Data: synthetic gaussian mixture (100000 x 128, 200 clusters, spread 1.5)
- Queries: 1000, k = 10, similarity = cosine
- Search threads: 4, JVM: OpenJDK 64-Bit Server VM 21.0.13.1, cores: 4

`scored` = average vectors scored per query (distance computations), the main cost driver. `hot MB` = the index's *estimated working set*: the data a search touches (graph or codes, plus vectors read for rescoring). It is an estimate, not measured resident memory; the v0.2 report below also gives measured retained heap.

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

## v0.2 report: recall, latency and memory (CI-gated)

Produced by `io.vse.bench.ReportBench`; the JSON is
[`results/bench-report-v0.2.0-dev-core.json`](results/bench-report-v0.2.0-dev-core.json) and
these tables are rendered from it by `io.vse.bench.ReportTables`. CI reruns the same command and
fails when a configuration or metric is missing, a value is impossible, or recall falls below
[`bench/thresholds.json`](../bench/thresholds.json) (QPS is advisory).

```bash
java -Xmx3g -cp target/vse.jar io.vse.bench.ReportBench --configs 5000x64,20000x64,100000x128 \
    --queries 300 --k 10 --threads 4 --selectivities 0.5,0.2,0.05,0.005 --seed 42 --suite core
```

Data:
- a deterministic gaussian mixture: n / 500 clusters (at least 10), unit-variance centres, noise
  spread 1.5
- cosine similarity
- 300 held-out queries
- exact top-100 ground truth

Measurement:
- 4 search threads; each row warms up for at least 150 ms, then is timed for at least 400 ms
  (up to 20 passes).
- R@1 and R@10 come from the k = 10 query. R@100 comes from an untimed k = 100 query with
  `num_candidates = max(100, ef)`, so it stays flat for ef ≤ 100.
- `heap MB` is retained heap measured after GC around the build. `working set MB` is the index's
  estimate. `GC %` is the share of the timed window spent in GC.
- Filters are real `range` queries on an integer attribute with 10,000 distinct values, run
  through `MetadataIndex`.

All numbers are from one 4-core container (JDK 21) and are throughput-relative to that machine;
recall and `scored/q` are not.

#### 5000x64 (spread 1.5, 4 threads)

| series | knob | R@1 | R@10 | R@100 | QPS | p50 ms | p95 ms | p99 ms | scored/q | build s | heap MB | working set MB | GC % |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Exact | - | 1.000 | 1.000 | 1.000 | 25079 | 0.123 | 0.156 | 0.187 | 5000 | 0.0 | 1.3 | 1.2 | 0.8 |
| HNSW | ef=10 | 0.873 | 0.805 | 0.982 | 131983 | 0.022 | 0.040 | 0.056 | 278 | 0.6 | 3.2 | 2.3 | 0.0 |
| HNSW | ef=20 | 0.957 | 0.933 | 0.982 | 81436 | 0.035 | 0.059 | 0.076 | 395 | 0.6 | 3.2 | 2.3 | 0.0 |
| HNSW | ef=50 | 0.993 | 0.991 | 0.982 | 54173 | 0.063 | 0.094 | 0.114 | 630 | 0.6 | 3.2 | 2.3 | 0.9 |
| HNSW | ef=100 | 1.000 | 0.998 | 0.982 | 39187 | 0.090 | 0.134 | 0.162 | 874 | 0.6 | 3.2 | 2.3 | 0.7 |
| HNSW | ef=200 | 1.000 | 0.999 | 0.994 | 24301 | 0.148 | 0.216 | 0.289 | 1260 | 0.6 | 3.2 | 2.3 | 0.4 |
| IVF int8 | nprobe=4 | 0.680 | 0.607 | 0.478 | 62149 | 0.029 | 0.172 | 0.233 | 229 | 0.3 | 1.9 | 0.4 | 0.0 |
| IVF int8 | nprobe=8 | 0.933 | 0.875 | 0.772 | 74388 | 0.044 | 0.060 | 0.069 | 396 | 0.3 | 1.9 | 0.4 | 1.2 |
| IVF int8 | nprobe=16 | 0.987 | 0.984 | 0.942 | 52810 | 0.067 | 0.088 | 0.101 | 641 | 0.3 | 1.9 | 0.4 | 0.0 |
| IVF int8 | nprobe=32 | 0.993 | 0.997 | 0.981 | 33730 | 0.111 | 0.136 | 0.151 | 1206 | 0.3 | 1.9 | 0.4 | 0.6 |

| selectivity | strategy | used | R@1 | R@10 | R@100 | QPS | p50 ms | p95 ms | p99 ms | scored/q |
|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 50% | auto | exact | 1.000 | 1.000 | 1.000 | 46068 | 0.072 | 0.095 | 0.110 | 2506 |
| 50% | exact | exact | 1.000 | 1.000 | 1.000 | 44350 | 0.070 | 0.097 | 0.344 | 2506 |
| 50% | filtered_traversal | filtered_traversal | 1.000 | 0.999 | 0.985 | 23426 | 0.156 | 0.219 | 0.263 | 1257 |
| 50% | two_hop | two_hop | 1.000 | 1.000 | 0.998 | 11814 | 0.308 | 0.443 | 0.496 | 1653 |
| 20% | auto | exact | 1.000 | 1.000 | 1.000 | 93106 | 0.030 | 0.045 | 0.053 | 1022 |
| 20% | exact | exact | 1.000 | 1.000 | 1.000 | 86805 | 0.031 | 0.045 | 0.049 | 1022 |
| 20% | filtered_traversal | filtered_traversal | 1.000 | 1.000 | 0.988 | 11535 | 0.333 | 0.418 | 0.465 | 2399 |
| 20% | two_hop | two_hop | 1.000 | 1.000 | 0.997 | 11377 | 0.334 | 0.437 | 0.485 | 899 |
| 5% | auto | exact | 1.000 | 1.000 | 1.000 | 207824 | 0.010 | 0.011 | 0.024 | 279 |
| 5% | exact | exact | 1.000 | 1.000 | 1.000 | 295785 | 0.010 | 0.017 | 0.025 | 279 |
| 5% | filtered_traversal | filtered_traversal | 1.000 | 1.000 | 0.999 | 3785 | 1.026 | 1.161 | 1.317 | 4792 |
| 5% | two_hop | two_hop | 1.000 | 1.000 | 0.997 | 9448 | 0.406 | 0.457 | 0.564 | 319 |
| 0.5% | auto | exact | 1.000 | 1.000 | 1.000 | 354636 | 0.001 | 0.003 | 0.004 | 21 |
| 0.5% | exact | exact | 1.000 | 1.000 | 1.000 | 421201 | 0.001 | 0.001 | 0.002 | 21 |
| 0.5% | filtered_traversal | filtered_traversal | 1.000 | 1.000 | 1.000 | 1778 | 2.260 | 2.383 | 2.976 | 5046 |
| 0.5% | two_hop | two_hop | 0.640 | 0.460 | 0.423 | 75292 | 0.064 | 0.087 | 0.101 | 56 |

Metadata postings for [attr (10,000 distinct ints),uid (unique)]: 1.499 MB estimated, built in 43.9 ms.

#### 20000x64 (spread 1.5, 4 threads)

| series | knob | R@1 | R@10 | R@100 | QPS | p50 ms | p95 ms | p99 ms | scored/q | build s | heap MB | working set MB | GC % |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Exact | - | 1.000 | 1.000 | 1.000 | 7246 | 0.528 | 0.592 | 0.653 | 20000 | 0.0 | 5.4 | 4.9 | 0.0 |
| HNSW | ef=10 | 0.813 | 0.740 | 0.945 | 97437 | 0.035 | 0.058 | 0.078 | 342 | 1.2 | 12.7 | 9.7 | 1.6 |
| HNSW | ef=20 | 0.940 | 0.880 | 0.945 | 62888 | 0.056 | 0.090 | 0.110 | 491 | 1.2 | 12.7 | 9.7 | 0.0 |
| HNSW | ef=50 | 0.990 | 0.965 | 0.945 | 35189 | 0.103 | 0.150 | 0.180 | 829 | 1.2 | 12.7 | 9.7 | 0.6 |
| HNSW | ef=100 | 0.993 | 0.987 | 0.945 | 20637 | 0.179 | 0.250 | 0.286 | 1282 | 1.2 | 12.7 | 9.7 | 1.0 |
| HNSW | ef=200 | 1.000 | 0.997 | 0.977 | 12914 | 0.287 | 0.434 | 0.513 | 2113 | 1.2 | 12.7 | 9.7 | 0.5 |
| IVF int8 | nprobe=4 | 0.823 | 0.809 | 0.709 | 66940 | 0.052 | 0.075 | 0.089 | 422 | 0.3 | 7.3 | 1.4 | 0.0 |
| IVF int8 | nprobe=8 | 0.960 | 0.945 | 0.870 | 50860 | 0.070 | 0.099 | 0.113 | 660 | 0.3 | 7.3 | 1.4 | 0.9 |
| IVF int8 | nprobe=16 | 0.987 | 0.975 | 0.922 | 31388 | 0.120 | 0.152 | 0.168 | 1250 | 0.3 | 7.3 | 1.4 | 0.0 |
| IVF int8 | nprobe=32 | 0.993 | 0.987 | 0.958 | 17577 | 0.218 | 0.261 | 0.280 | 2477 | 0.3 | 7.3 | 1.4 | 0.0 |

| selectivity | strategy | used | R@1 | R@10 | R@100 | QPS | p50 ms | p95 ms | p99 ms | scored/q |
|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 50% | auto | filtered_traversal | 1.000 | 0.993 | 0.951 | 13456 | 0.278 | 0.402 | 0.465 | 2120 |
| 50% | exact | exact | 1.000 | 1.000 | 1.000 | 8392 | 0.433 | 0.602 | 0.640 | 9972 |
| 50% | filtered_traversal | filtered_traversal | 1.000 | 0.993 | 0.951 | 13258 | 0.282 | 0.407 | 0.478 | 2120 |
| 50% | two_hop | two_hop | 1.000 | 0.997 | 0.987 | 5128 | 0.737 | 1.057 | 1.473 | 4246 |
| 20% | auto | exact | 1.000 | 1.000 | 1.000 | 15775 | 0.227 | 0.326 | 0.341 | 4018 |
| 20% | exact | exact | 1.000 | 1.000 | 1.000 | 15676 | 0.227 | 0.334 | 0.348 | 4018 |
| 20% | filtered_traversal | filtered_traversal | 0.997 | 0.998 | 0.958 | 5607 | 0.680 | 0.923 | 1.360 | 4738 |
| 20% | two_hop | two_hop | 1.000 | 1.000 | 0.985 | 5482 | 0.699 | 0.937 | 1.021 | 2559 |
| 5% | auto | exact | 1.000 | 1.000 | 1.000 | 96478 | 0.035 | 0.050 | 0.058 | 1032 |
| 5% | exact | exact | 1.000 | 1.000 | 1.000 | 96148 | 0.035 | 0.049 | 0.056 | 1032 |
| 5% | filtered_traversal | filtered_traversal | 1.000 | 1.000 | 0.990 | 1762 | 2.186 | 2.734 | 3.172 | 13079 |
| 5% | two_hop | two_hop | 1.000 | 0.998 | 0.972 | 5896 | 0.666 | 0.750 | 0.907 | 888 |
| 0.5% | auto | exact | 1.000 | 1.000 | 1.000 | 302947 | 0.005 | 0.005 | 0.013 | 104 |
| 0.5% | exact | exact | 1.000 | 1.000 | 1.000 | 196813 | 0.005 | 0.005 | 0.011 | 104 |
| 0.5% | filtered_traversal | filtered_traversal | 1.000 | 1.000 | 1.000 | 408 | 9.937 | 11.178 | 11.768 | 20065 |
| 0.5% | two_hop | two_hop | 0.873 | 0.849 | 0.838 | 8286 | 0.499 | 0.559 | 0.714 | 155 |

Metadata postings for [attr (10,000 distinct ints),uid (unique)]: 4.595 MB estimated, built in 36.4 ms.

#### 100000x128 (spread 1.5, 4 threads)

| series | knob | R@1 | R@10 | R@100 | QPS | p50 ms | p95 ms | p99 ms | scored/q | build s | heap MB | working set MB | GC % |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Exact | - | 1.000 | 1.000 | 1.000 | 866 | 4.153 | 8.680 | 10.457 | 100000 | 0.0 | 50.9 | 48.8 | 0.0 |
| HNSW | ef=10 | 0.720 | 0.684 | 0.970 | 40426 | 0.084 | 0.147 | 0.183 | 397 | 11.8 | 89.7 | 71.6 | 0.0 |
| HNSW | ef=20 | 0.923 | 0.885 | 0.970 | 27661 | 0.127 | 0.209 | 0.252 | 544 | 11.8 | 89.7 | 71.6 | 0.0 |
| HNSW | ef=50 | 0.983 | 0.980 | 0.970 | 18008 | 0.205 | 0.298 | 0.349 | 790 | 11.8 | 89.7 | 71.6 | 0.0 |
| HNSW | ef=100 | 0.993 | 0.996 | 0.970 | 12855 | 0.289 | 0.412 | 0.485 | 1055 | 11.8 | 89.7 | 71.6 | 0.0 |
| HNSW | ef=200 | 0.993 | 0.997 | 0.979 | 8661 | 0.428 | 0.612 | 0.729 | 1520 | 11.8 | 89.7 | 71.6 | 0.0 |
| IVF int8 | nprobe=4 | 0.987 | 0.988 | 0.963 | 19145 | 0.187 | 0.295 | 0.331 | 820 | 2.8 | 69.5 | 13.3 | 0.0 |
| IVF int8 | nprobe=8 | 1.000 | 0.997 | 0.980 | 11925 | 0.322 | 0.441 | 0.481 | 1622 | 2.8 | 69.5 | 13.3 | 0.0 |
| IVF int8 | nprobe=16 | 1.000 | 0.999 | 0.986 | 6756 | 0.574 | 0.741 | 0.836 | 3263 | 2.8 | 69.5 | 13.3 | 0.0 |
| IVF int8 | nprobe=32 | 1.000 | 0.999 | 0.991 | 3637 | 1.076 | 1.300 | 1.446 | 6520 | 2.8 | 69.5 | 13.3 | 0.0 |

| selectivity | strategy | used | R@1 | R@10 | R@100 | QPS | p50 ms | p95 ms | p99 ms | scored/q |
|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 50% | auto | filtered_traversal | 0.993 | 0.995 | 0.948 | 8565 | 0.435 | 0.599 | 0.732 | 1512 |
| 50% | exact | exact | 1.000 | 1.000 | 1.000 | 923 | 3.785 | 8.436 | 9.970 | 49866 |
| 50% | filtered_traversal | filtered_traversal | 0.993 | 0.995 | 0.948 | 8811 | 0.424 | 0.591 | 0.737 | 1512 |
| 50% | two_hop | two_hop | 0.997 | 0.997 | 0.961 | 3189 | 1.143 | 1.755 | 2.958 | 3827 |
| 20% | auto | two_hop | 1.000 | 0.995 | 0.886 | 3413 | 1.128 | 1.564 | 1.812 | 3036 |
| 20% | exact | exact | 1.000 | 1.000 | 1.000 | 1942 | 1.814 | 2.449 | 2.495 | 19947 |
| 20% | filtered_traversal | filtered_traversal | 0.993 | 0.994 | 0.854 | 3308 | 1.146 | 1.720 | 1.888 | 3890 |
| 20% | two_hop | two_hop | 1.000 | 0.995 | 0.886 | 3102 | 1.257 | 1.741 | 1.960 | 3036 |
| 5% | auto | exact | 1.000 | 1.000 | 1.000 | 5099 | 0.744 | 0.850 | 0.929 | 4966 |
| 5% | exact | exact | 1.000 | 1.000 | 1.000 | 5006 | 0.756 | 0.843 | 1.203 | 4966 |
| 5% | filtered_traversal | filtered_traversal | 1.000 | 0.997 | 0.831 | 610 | 6.473 | 7.895 | 8.895 | 21334 |
| 5% | two_hop | two_hop | 1.000 | 0.981 | 0.691 | 3657 | 1.031 | 1.320 | 1.439 | 1403 |
| 0.5% | auto | exact | 1.000 | 1.000 | 1.000 | 119006 | 0.028 | 0.044 | 0.050 | 499 |
| 0.5% | exact | exact | 1.000 | 1.000 | 1.000 | 116981 | 0.028 | 0.044 | 0.058 | 499 |
| 0.5% | filtered_traversal | filtered_traversal | 1.000 | 0.999 | 0.983 | 116 | 34.009 | 38.915 | 41.738 | 83843 |
| 0.5% | two_hop | two_hop | 0.623 | 0.443 | 0.348 | 6839 | 0.657 | 0.869 | 0.972 | 230 |

Metadata postings for [attr (10,000 distinct ints),uid (unique)]: 15.469 MB estimated, built in 128.9 ms.

What the filter tables show:
- AUTO's choice matches the fastest strategy within noise in every row.
- At 0.5% selectivity, two-hop recall collapses (0.44–0.85) because the predicate subgraph
  fragments; AUTO never picks it there.
- At 100k, filtered traversal at 0.5% scores 84k vectors per query (116 QPS). The exact scan of
  the ~500 matches runs at 117k QPS.

## Adaptive filtered search

For cosine vectors with at least 32 dimensions, the default AUTO planner samples every 16th
completed insertion from size 512. It reuses the nearest layer-zero score from graph construction.
After 32 samples, it compares the average normalized excess cosine with the expected nearest
cosine for random unit vectors. The average gives recent samples weight 1/128 after 128 samples.

- Above 0.55, tight neighborhoods halve the scan budget in the two-hop selectivity range.
  For filters between the reduced and original budgets, if ef is at least twice k, AUTO first
  tries a beam of max(2 × k, floor(ef / 4)). If the kth cosine is below 0.60 or fewer than k
  matches return, it scans the matches exactly. This avoids long walks outside a tight cluster.
- Below 0.04, diffuse neighborhoods raise the scan budget up to tenfold. The additional
  allowance never raises it past 65,536 matches. Beyond the budget, AUTO tries four more
  layer-zero entries and up to four times the beam width, capping the increase at 1,000.
- Other cases retain the base budget. Nondefault ratios, forced strategies and unfiltered
  queries keep their previous behavior. A ratio of zero disables cost calibration.

These are heuristics for the default cosine index. Graph traversal remains approximate. Use
`filter_strategy: exact` for guaranteed recall. To reproduce the CI checks, run the planner
suite for 20000x64 and 100000x128, then run `python3 bench/check-planner.py REPORT.json SIZE`
for each size. The check covers both thread counts, both filter types and 5%, 20% and 50%
selectivity. It requires exact R@10 on the diffuse cases and reports AUTO QPS relative to the
fastest forced strategy. Timing varies across runners and stays advisory.

## Planner validation before adaptive search (v0.2 baseline)

`auto` scans exactly when the filter matches at most `exact_cost_ratio × ef × m` documents
(4 × 100 × 16 = 6,400 here) or below 1% selectivity; otherwise it traverses the graph (two-hop
below 30%). The matrix below checks that rule against every forced strategy and against the 0.1
planner (`exact_cost_ratio = 0`). It covers:
- two sizes
- clustered data (spread 0.5: 80% of the variance is between clusters) and near-isotropic data
  (spread 10: under 1%)
- 1 and 4 threads
- range filters, and `terms` filters over unique values (high-cardinality metadata)

JSON: [`results/bench-report-v0.2.0-dev-planner.json`](results/bench-report-v0.2.0-dev-planner.json).

```bash
java -Xmx3g -cp target/vse.jar io.vse.bench.ReportBench --configs 20000x64,100000x128 \
    --queries 300 --k 10 --seed 42 --suite planner
```

> **Noise.** Short test runs shared the machine during parts of this run. Rows where AUTO and the
> best forced strategy run the *same* strategy show the resulting QPS noise: ratios from 0.73
> to 1.26, plus one outlier at 0.47 (100k clustered, 4 threads, range 50%: 5.2k vs 11.0k).
> Recall and the chosen strategy are unaffected. Treat QPS ratios between 0.7 and 1.3 as ties.

#### Planner: 20000x64 (clustered, spread 0.5)

| threads | filter | selectivity | AUTO picks | AUTO QPS | AUTO R@10 | best forced | best QPS | best R@10 | AUTO / best | ratio=0 picks | ratio=0 QPS | ratio=0 R@10 |
|---:|---|---:|---|---:|---:|---|---:|---:|---:|---|---:|---:|
| 1 | range | 50% | filtered_traversal | 5538 | 1.000 | filtered_traversal | 5667 | 1.000 | 0.98 | filtered_traversal | 6620 | 1.000 |
| 1 | range | 20% | exact | 3133 | 1.000 | two_hop | 4922 | 0.999 | 0.64 | two_hop | 5153 | 1.000 |
| 1 | range | 5% | exact | 23129 | 1.000 | exact | 22254 | 1.000 | 1.04 | two_hop | 3005 | 0.995 |
| 1 | range | 0.5% | exact | 76330 | 1.000 | exact | 76710 | 1.000 | 1.00 | exact | 75821 | 1.000 |
| 1 | unique_terms | 50% | filtered_traversal | 5921 | 1.000 | filtered_traversal | 6210 | 1.000 | 0.95 | filtered_traversal | 6251 | 1.000 |
| 1 | unique_terms | 20% | exact | 3008 | 1.000 | two_hop | 4684 | 1.000 | 0.64 | two_hop | 4720 | 1.000 |
| 1 | unique_terms | 5% | exact | 23012 | 1.000 | exact | 23359 | 1.000 | 0.99 | two_hop | 2968 | 0.999 |
| 1 | unique_terms | 0.5% | exact | 78248 | 1.000 | exact | 79184 | 1.000 | 0.99 | exact | 80619 | 1.000 |
| 4 | range | 50% | filtered_traversal | 28565 | 1.000 | filtered_traversal | 28514 | 1.000 | 1.00 | filtered_traversal | 30118 | 1.000 |
| 4 | range | 20% | exact | 14995 | 1.000 | two_hop | 21403 | 0.999 | 0.70 | two_hop | 22032 | 1.000 |
| 4 | range | 5% | exact | 99856 | 1.000 | exact | 103639 | 1.000 | 0.96 | two_hop | 10811 | 0.995 |
| 4 | range | 0.5% | exact | 263303 | 1.000 | exact | 282757 | 1.000 | 0.93 | exact | 204272 | 1.000 |
| 4 | unique_terms | 50% | filtered_traversal | 28141 | 1.000 | filtered_traversal | 28528 | 1.000 | 0.99 | filtered_traversal | 31439 | 1.000 |
| 4 | unique_terms | 20% | exact | 15480 | 1.000 | two_hop | 21147 | 1.000 | 0.73 | two_hop | 21425 | 1.000 |
| 4 | unique_terms | 5% | exact | 102959 | 1.000 | exact | 67605 | 1.000 | 1.52 | two_hop | 6439 | 0.999 |
| 4 | unique_terms | 0.5% | exact | 187672 | 1.000 | exact | 162938 | 1.000 | 1.15 | exact | 219353 | 1.000 |

Best forced = the fastest of exact, filtered_traversal and two_hop with R@10 >= 0.9. AUTO / best near 1.0 means the planner picked the right strategy; "lower recall" marks rows where AUTO is more than 0.02 below it.

#### Planner: 20000x64 (near-isotropic, spread 10.0)

| threads | filter | selectivity | AUTO picks | AUTO QPS | AUTO R@10 | best forced | best QPS | best R@10 | AUTO / best | ratio=0 picks | ratio=0 QPS | ratio=0 R@10 |
|---:|---|---:|---|---:|---:|---|---:|---:|---:|---|---:|---:|
| 1 | range | 50% | filtered_traversal | 1296 | 0.969 | exact | 1826 | 1.000 | 0.71 (lower recall) | filtered_traversal | 1324 | 0.967 |
| 1 | range | 20% | exact | 3027 | 1.000 | exact | 3008 | 1.000 | 1.01 | two_hop | 725 | 1.000 |
| 1 | range | 5% | exact | 22641 | 1.000 | exact | 22792 | 1.000 | 0.99 | two_hop -> exact | 1335 | 1.000 |
| 1 | range | 0.5% | exact | 124675 | 1.000 | exact | 137513 | 1.000 | 0.91 | exact | 71750 | 1.000 |
| 1 | unique_terms | 50% | filtered_traversal | 1318 | 0.965 | exact | 1815 | 1.000 | 0.73 (lower recall) | filtered_traversal | 1340 | 0.967 |
| 1 | unique_terms | 20% | exact | 3170 | 1.000 | exact | 3224 | 1.000 | 0.98 | two_hop | 693 | 0.999 |
| 1 | unique_terms | 5% | exact | 21848 | 1.000 | exact | 21255 | 1.000 | 1.03 | two_hop -> exact | 1348 | 1.000 |
| 1 | unique_terms | 0.5% | exact | 69805 | 1.000 | exact | 70557 | 1.000 | 0.99 | exact | 70529 | 1.000 |
| 4 | range | 50% | filtered_traversal | 5045 | 0.969 | exact | 4288 | 1.000 | 1.18 (lower recall) | filtered_traversal | 3005 | 0.967 |
| 4 | range | 20% | exact | 8456 | 1.000 | exact | 11030 | 1.000 | 0.77 | two_hop | 2982 | 1.000 |
| 4 | range | 5% | exact | 96326 | 1.000 | exact | 96650 | 1.000 | 1.00 | two_hop -> exact | 5299 | 1.000 |
| 4 | range | 0.5% | exact | 176396 | 1.000 | exact | 202850 | 1.000 | 0.87 | exact | 166783 | 1.000 |
| 4 | unique_terms | 50% | filtered_traversal | 5282 | 0.965 | exact | 7037 | 1.000 | 0.75 (lower recall) | filtered_traversal | 5350 | 0.967 |
| 4 | unique_terms | 20% | exact | 12320 | 1.000 | exact | 12205 | 1.000 | 1.01 | two_hop | 2041 | 0.999 |
| 4 | unique_terms | 5% | exact | 41868 | 1.000 | exact | 41030 | 1.000 | 1.02 | two_hop -> exact | 4938 | 1.000 |
| 4 | unique_terms | 0.5% | exact | 213704 | 1.000 | exact | 219344 | 1.000 | 0.97 | exact | 240648 | 1.000 |

Best forced = the fastest of exact, filtered_traversal and two_hop with R@10 >= 0.9. AUTO / best near 1.0 means the planner picked the right strategy; "lower recall" marks rows where AUTO is more than 0.02 below it.

#### Planner: 100000x128 (clustered, spread 0.5)

| threads | filter | selectivity | AUTO picks | AUTO QPS | AUTO R@10 | best forced | best QPS | best R@10 | AUTO / best | ratio=0 picks | ratio=0 QPS | ratio=0 R@10 |
|---:|---|---:|---|---:|---:|---|---:|---:|---:|---|---:|---:|
| 1 | range | 50% | filtered_traversal | 2259 | 1.000 | filtered_traversal | 2287 | 1.000 | 0.99 | filtered_traversal | 2703 | 1.000 |
| 1 | range | 20% | two_hop | 1721 | 1.000 | two_hop | 1728 | 1.000 | 1.00 | two_hop | 1754 | 1.000 |
| 1 | range | 5% | exact | 1168 | 1.000 | exact | 1168 | 1.000 | 1.00 | two_hop | 1182 | 0.999 |
| 1 | range | 0.5% | exact | 24564 | 1.000 | exact | 24576 | 1.000 | 1.00 | exact | 24309 | 1.000 |
| 1 | unique_terms | 50% | filtered_traversal | 2307 | 0.999 | filtered_traversal | 2282 | 0.999 | 1.01 | filtered_traversal | 2854 | 0.999 |
| 1 | unique_terms | 20% | two_hop | 1651 | 1.000 | two_hop | 1725 | 1.000 | 0.96 | two_hop | 1702 | 1.000 |
| 1 | unique_terms | 5% | exact | 1260 | 1.000 | exact | 1265 | 1.000 | 1.00 | two_hop | 1278 | 0.998 |
| 1 | unique_terms | 0.5% | exact | 24558 | 1.000 | exact | 24594 | 1.000 | 1.00 | exact | 28330 | 1.000 |
| 4 | range | 50% | filtered_traversal | 5163 | 1.000 | filtered_traversal | 11028 | 1.000 | 0.47 | filtered_traversal | 14102 | 1.000 |
| 4 | range | 20% | two_hop | 9068 | 1.000 | two_hop | 9499 | 1.000 | 0.95 | two_hop | 9507 | 1.000 |
| 4 | range | 5% | exact | 5271 | 1.000 | two_hop | 7168 | 0.999 | 0.74 | two_hop | 7243 | 0.999 |
| 4 | range | 0.5% | exact | 116209 | 1.000 | exact | 115322 | 1.000 | 1.01 | exact | 105966 | 1.000 |
| 4 | unique_terms | 50% | filtered_traversal | 14442 | 0.999 | filtered_traversal | 13918 | 0.999 | 1.04 | filtered_traversal | 14008 | 0.999 |
| 4 | unique_terms | 20% | two_hop | 9066 | 1.000 | two_hop | 10019 | 1.000 | 0.90 | two_hop | 9946 | 1.000 |
| 4 | unique_terms | 5% | exact | 5210 | 1.000 | two_hop | 7224 | 0.998 | 0.72 | two_hop | 7058 | 0.998 |
| 4 | unique_terms | 0.5% | exact | 113882 | 1.000 | exact | 90321 | 1.000 | 1.26 | exact | 111745 | 1.000 |

Best forced = the fastest of exact, filtered_traversal and two_hop with R@10 >= 0.9. AUTO / best near 1.0 means the planner picked the right strategy; "lower recall" marks rows where AUTO is more than 0.02 below it.

#### Planner: 100000x128 (near-isotropic, spread 10.0)

| threads | filter | selectivity | AUTO picks | AUTO QPS | AUTO R@10 | best forced | best QPS | best R@10 | AUTO / best | ratio=0 picks | ratio=0 QPS | ratio=0 R@10 |
|---:|---|---:|---|---:|---:|---|---:|---:|---:|---|---:|---:|
| 1 | range | 50% | filtered_traversal | 505 | 0.489 | exact | 691 | 1.000 | 0.73 (lower recall) | filtered_traversal | 463 | 0.500 |
| 1 | range | 20% | two_hop | 175 | 0.829 | exact | 385 | 1.000 | 0.45 (lower recall) | two_hop | 157 | 0.828 |
| 1 | range | 5% | exact | 1138 | 1.000 | exact | 1136 | 1.000 | 1.00 | two_hop | 514 | 0.827 |
| 1 | range | 0.5% | exact | 25177 | 1.000 | exact | 24970 | 1.000 | 1.01 | exact | 24543 | 1.000 |
| 1 | unique_terms | 50% | filtered_traversal | 394 | 0.496 | exact | 698 | 1.000 | 0.56 (lower recall) | filtered_traversal | 383 | 0.493 |
| 1 | unique_terms | 20% | two_hop | 182 | 0.825 | exact | 399 | 1.000 | 0.46 (lower recall) | two_hop | 255 | 0.828 |
| 1 | unique_terms | 5% | exact | 1547 | 1.000 | exact | 1549 | 1.000 | 1.00 | two_hop | 390 | 0.809 |
| 1 | unique_terms | 0.5% | exact | 24483 | 1.000 | exact | 24814 | 1.000 | 0.99 | exact | 24829 | 1.000 |
| 4 | range | 50% | filtered_traversal | 2664 | 0.489 | exact | 815 | 1.000 | 3.27 (lower recall) | filtered_traversal | 2362 | 0.500 |
| 4 | range | 20% | two_hop | 968 | 0.829 | exact | 1635 | 1.000 | 0.59 (lower recall) | two_hop | 991 | 0.828 |
| 4 | range | 5% | exact | 4748 | 1.000 | exact | 4709 | 1.000 | 1.01 | two_hop | 2078 | 0.827 |
| 4 | range | 0.5% | exact | 79379 | 1.000 | exact | 108264 | 1.000 | 0.73 | exact | 115029 | 1.000 |
| 4 | unique_terms | 50% | filtered_traversal | 2571 | 0.496 | exact | 815 | 1.000 | 3.15 (lower recall) | filtered_traversal | 2214 | 0.493 |
| 4 | unique_terms | 20% | two_hop | 973 | 0.825 | exact | 1558 | 1.000 | 0.62 (lower recall) | two_hop | 956 | 0.828 |
| 4 | unique_terms | 5% | exact | 4545 | 1.000 | exact | 4561 | 1.000 | 1.00 | two_hop | 2073 | 0.809 |
| 4 | unique_terms | 0.5% | exact | 111561 | 1.000 | exact | 110443 | 1.000 | 1.01 | exact | 113201 | 1.000 |

Best forced = the fastest of exact, filtered_traversal and two_hop with R@10 >= 0.9. AUTO / best near 1.0 means the planner picked the right strategy; "lower recall" marks rows where AUTO is more than 0.02 below it.

### Findings

1. **Where the rule is right.** Clustered data at 0.5% and 50%, and every 5% row except
   100k clustered at 4 threads: AUTO runs the fastest strategy, with recall 1.000 or within 0.003
   of it.
2. **v0.2 against the 0.1 planner.** At 5% selectivity the 0.1 planner ran two-hop:
   - 20k clustered: 3.0k against 23.1k QPS (1 thread)
   - 100k near-isotropic: 0.83 recall against 1.000 (1 thread, range)

   v0.2 scans exactly in both. Where the two planners make different choices, v0.2's recall is
   never lower. Where they make the same choice, they differ by at most 0.011, because the
   `exact_cost_ratio = 0` rows run on a separately built graph.
3. **Throughput miss on tightly clustered data at mid selectivity.**
   - 20k/20% (4,000 matches): AUTO scans at 3.0–3.1k QPS (1 thread); two-hop reaches 4.7–4.9k
     (0.64×).
   - 100k/5% with 4 threads: exact gives 5.2k QPS against two-hop's 7.2k (0.72–0.74×). That
     is at the edge of the noise band, and with 1 thread the two tie.

   The fixed ratio of 4 overestimates graph cost when clusters are tight and the graph converges
   fast. Recall is identical (1.000), so the cost is throughput only. On the moderately clustered
   core data (spread 1.5) the same 20k/20% cell is the other way round: exact 15.7k against
   two-hop 5.5k QPS.
4. **Recall miss on near-isotropic data at 20–50% selectivity (100k).**
   - Graph search loses most of its recall on this data: filtered traversal reaches 0.49 R@10 at
     50%, two-hop 0.83 at 20%.
   - AUTO still picks the graph because the match count exceeds 6,400. At 20% the exact scan is
     both faster (385 against 175 QPS, 1 thread) and exact.
   - The 0.1 planner makes the same choice, so this is not a regression, but the cost model has
     no recall term and assumes traversal cost ≈ `ef × m`. That fails when the data has no
     structure.
   - Workarounds today: `filter_strategy: exact` per request, or a larger `exact_cost_ratio` on
     such indices.

The archived results above describe the fixed-cost planner. CI retains the original thresholds
for the historical report and additionally runs the adaptive checks on freshly built indexes.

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

### Concurrent HTTP comparison

Run both servers, then execute the same workload as CI.

```bash
java -cp target/vse.jar io.vse.es.EsCompare --es http://localhost:9200 \
  --vse http://127.0.0.1:9400 --n 10000 --dims 64 --queries 300 --clients 1,4,8 --json es-compare.json
```

Each client count gets a warm-up pass and a measured pass over the same 300 queries per engine,
with one outstanding request per worker. QPS uses elapsed wall time and percentiles use individual
HTTP request times. Recall comparisons run outside the timed interval. The `vse-es-compare/2`
report records clients and query counts for each row. The in-process reference stays single-threaded.
The default is one client. The harness creates unique temporary indexes and removes them after use.
This is a closed-loop unfiltered kNN test on a shared runner. Repeat on dedicated hardware before
drawing capacity conclusions.

### Same HTTP path (v0.2 single-client baseline)

`io.vse.es.EsCompare --vse`. One HTTP client sends identical `/{index}/_bulk` loads and `knn`
`_search` requests to both engines, one at a time, after the same warm-up pass.

Setup:
- Elasticsearch 8.17.0 in Docker: single node, 2 GB heap, refreshed and force-merged to one
  segment.
- vse 0.2.0-SNAPSHOT as a server: `java -Xms2g -Xmx2g -jar target/vse.jar`, flushed after
  loading.
- Both on the same 4-core container as the client.
- Same HNSW parameters (m = 16, ef_construction = 100, num_candidates = 100), cosine, k = 10,
  300 queries, seed 42.

JSON: [`results/es-compare-10000x64-v0.2.0-dev.json`](results/es-compare-10000x64-v0.2.0-dev.json),
[`results/es-compare-50000x128-v0.2.0-dev.json`](results/es-compare-50000x128-v0.2.0-dev.json).

**10,000 × 64** (the configuration CI runs)

| engine | path | build s | recall@10 | p50 ms | p95 ms | p99 ms | QPS (1 client) |
|---|---|---:|---:|---:|---:|---:|---:|
| elasticsearch | HTTP | 2.5 | 0.993 | 3.51 | 5.45 | 7.38 | 265 |
| vse | HTTP | 1.4 | 0.994 | 1.26 | 4.18 | 7.04 | 605 |
| vse | in-process (reference only) | 0.7 | 0.994 | 0.14 | 0.22 | 0.29 | 6,389 |

**50,000 × 128**

| engine | path | build s | recall@10 | p50 ms | p95 ms | p99 ms | QPS (1 client) |
|---|---|---:|---:|---:|---:|---:|---:|
| elasticsearch | HTTP | 14.2 | 0.999 | 3.20 | 4.90 | 7.61 | 289 |
| vse | HTTP | 7.3 | 0.997 | 1.23 | 1.66 | 4.31 | 738 |
| vse | in-process (reference only) | 4.7 | 0.997 | 0.25 | 0.34 | 0.41 | 3,825 |

What this supports:
- At the same graph parameters, recall is equal within 0.002.
- On this machine, for single-client sequential kNN over HTTP, vse's median latency is about
  2.6–2.8× lower than Elasticsearch's. The p99s are close at 10k (7.0 against 7.4 ms).

What it does not support:
- Claims about concurrent throughput, filtered or hybrid queries, quantized indexes, larger
  corpora or production-sized clusters. None of these were measured.

Measurement details:
- "build s" is the time until searchable: HTTP bulk load plus flush for vse, plus refresh and
  force merge for Elasticsearch.
- Elasticsearch ran in a container and vse on the host JVM; both shared the client's 4 cores.
- The in-process rows have no HTTP or JSON cost and are not comparable with the HTTP rows.

Before v0.2 the vse HTTP path paid ~40 ms per keep-alive request to Nagle's algorithm (fixed;
see CHANGELOG): an HTTP comparison then would have shown vse over 10× *slower* (44 ms p50).

### Earlier in-process comparison (v0.1)

The table the v0.1 docs published, kept for its recall comparison. Its vse latencies are
in-process and not comparable with Elasticsearch's.

| engine | index | build s | recall@10 | p50 ms | p99 ms |
|---|---|---:|---:|---:|---:|
| elasticsearch | hnsw (m=16, efc=100, nc=100) | 11.8 | 0.999 | 3.32 | 10.34 |
| elasticsearch | int8_hnsw (m=16, efc=100, nc=100) | 10.3 | 0.911 | 2.90 | 6.78 |
| vse (in-process) | hnsw (m=16, efc=100, ef=100) | 4.1 | 0.997 | 0.19 | 0.31 |

Elasticsearch `int8_hnsw` in 8.17 returns quantized scores without full-precision rescoring by
default and lost about 9 points of recall on this data. vse's residual int8 IVF with rescoring
keeps 0.998 (see the quantization table above). This was not re-measured for v0.2.

## Takeaways

1. **HNSW vs IVF.** On structured data, IVF with a well-sized `nlist` is competitive (0.990 recall
   at 736 vectors scored vs HNSW's 0.983 at 791). On the hard isotropic set, HNSW reaches higher
   recall for the same work (0.615 at ~3k scored vs IVF's 0.580 at ~4.6k) and is the safer default.
2. **Residual quantization matters.** Quantizing `x − centroid` instead of `x` lifted int8 recall
   from 0.867 to 0.998 in development runs, with a 3.7x smaller estimated working set and slightly
   higher QPS.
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
