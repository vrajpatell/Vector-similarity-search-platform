package io.vse.server;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-process resource limits. Every limit here applies to one server process only; quotas
 * across processes or instances (e.g. many serverless instances) need a gateway in front.
 *
 * @param maxBodyBytes largest request body; checked against Content-Length before reading
 * @param maxBulkOps operations per {@code _bulk} request
 * @param maxConcurrentSearches searches running at once; more wait up to {@code queueTimeoutMillis}
 * @param maxConcurrentWrites write requests (doc, bulk, flush) running at once
 * @param queueTimeoutMillis how long a request waits for a slot before {@code 429}
 * @param maxResultWindow largest {@code size}, {@code k} and fusion window
 * @param maxNumCandidates largest {@code num_candidates} (HNSW candidate queue)
 * @param maxHnswM largest graph degree accepted when creating an index
 * @param maxEfConstruction largest {@code ef_construction} accepted when creating an index
 * @param maxIvfNlist largest IVF {@code nlist}
 * @param heapLimit fraction of the heap, measured after GC, above which writes, benchmarks and
 *     index creation are refused with {@code 429 circuit_breaking_exception} (1 disables)
 * @param expensivePerMinute per-client budget for benchmarks, explorer builds, demo loads,
 *     force merges and backups (0 disables)
 * @param requestsPerMinute per-client budget for all other API requests (0 disables)
 * @param requestTimeoutSeconds time allowed to receive a request and to send a response
 * @param benchTimeoutMillis a benchmark job running longer is cancelled and its memory released
 * @param benchMaxN largest benchmark corpus
 * @param benchMaxDims largest benchmark dimensionality
 * @param benchMaxValues largest {@code n * dims}
 * @param benchMaxQueries most benchmark queries
 * @param benchMaxConfigs most benchmark configurations per job
 * @param explorerMaxPoints largest HNSW explorer graph
 */
public record Limits(long maxBodyBytes, int maxBulkOps, int maxConcurrentSearches,
                     int maxConcurrentWrites, long queueTimeoutMillis, int maxResultWindow,
                     int maxNumCandidates, int maxHnswM, int maxEfConstruction, int maxIvfNlist,
                     double heapLimit, int expensivePerMinute, int requestsPerMinute,
                     int requestTimeoutSeconds, long benchTimeoutMillis, int benchMaxN,
                     int benchMaxDims, long benchMaxValues, int benchMaxQueries,
                     int benchMaxConfigs, int explorerMaxPoints) {

  public Limits {
    if (maxBodyBytes < 1024 || maxBulkOps < 1 || maxConcurrentSearches < 1
        || maxConcurrentWrites < 1 || queueTimeoutMillis < 0 || maxResultWindow < 1
        || maxNumCandidates < 1 || heapLimit <= 0 || heapLimit > 1 || benchTimeoutMillis < 1) {
      throw new IllegalArgumentException("invalid limits: " + this);
    }
  }

  /** A dedicated server: generous, but every dimension is bounded. */
  public static Limits defaults() {
    int cores = Runtime.getRuntime().availableProcessors();
    return new Limits(200L << 20, 100_000, Math.max(8, cores * 8), Math.max(4, cores * 2), 1_000,
        10_000, 10_000, 128, 2_048, 65_536, 0.92, 30, 0, 300, 15 * 60_000L,
        200_000, 1_024, 40_000_000L, 2_000, 80, 6_000);
  }

  /**
   * The public read-only demo: the same caps the serverless demo adapter enforces
   * ({@code api/index.mjs}), so a public benchmark stays within a small instance.
   */
  public static Limits demo() {
    return new Limits(16 << 10, 1, 8, 1, 500, 100, 1_000, 32, 200, 1_024, 0.85, 6, 600, 30,
        30_000L, 5_000, 64, 320_000L, 120, 18, 2_000);
  }

  public static Limits named(String name) {
    return switch (name == null ? "default" : name.trim().toLowerCase()) {
      case "default", "" -> defaults();
      case "demo" -> demo();
      default -> throw new IllegalArgumentException("unknown limits profile [" + name
          + "]: expected default or demo");
    };
  }

  public Limits withBodyBytes(long bytes) {
    return new Limits(bytes, maxBulkOps, maxConcurrentSearches, maxConcurrentWrites,
        queueTimeoutMillis, maxResultWindow, maxNumCandidates, maxHnswM, maxEfConstruction,
        maxIvfNlist, heapLimit, expensivePerMinute, requestsPerMinute, requestTimeoutSeconds,
        benchTimeoutMillis, benchMaxN, benchMaxDims, benchMaxValues, benchMaxQueries,
        benchMaxConfigs, explorerMaxPoints);
  }

  public Limits withBenchTimeoutMillis(long millis) {
    return new Limits(maxBodyBytes, maxBulkOps, maxConcurrentSearches, maxConcurrentWrites,
        queueTimeoutMillis, maxResultWindow, maxNumCandidates, maxHnswM, maxEfConstruction,
        maxIvfNlist, heapLimit, expensivePerMinute, requestsPerMinute, requestTimeoutSeconds,
        millis, benchMaxN, benchMaxDims, benchMaxValues, benchMaxQueries, benchMaxConfigs,
        explorerMaxPoints);
  }

  public Limits withConcurrency(int searches, int writes, long queueTimeoutMillis) {
    return new Limits(maxBodyBytes, maxBulkOps, searches, writes, queueTimeoutMillis,
        maxResultWindow, maxNumCandidates, maxHnswM, maxEfConstruction, maxIvfNlist, heapLimit,
        expensivePerMinute, requestsPerMinute, requestTimeoutSeconds, benchTimeoutMillis,
        benchMaxN, benchMaxDims, benchMaxValues, benchMaxQueries, benchMaxConfigs,
        explorerMaxPoints);
  }

  public Limits withRates(int expensivePerMinute, int requestsPerMinute) {
    return new Limits(maxBodyBytes, maxBulkOps, maxConcurrentSearches, maxConcurrentWrites,
        queueTimeoutMillis, maxResultWindow, maxNumCandidates, maxHnswM, maxEfConstruction,
        maxIvfNlist, heapLimit, expensivePerMinute, requestsPerMinute, requestTimeoutSeconds,
        benchTimeoutMillis, benchMaxN, benchMaxDims, benchMaxValues, benchMaxQueries,
        benchMaxConfigs, explorerMaxPoints);
  }

  public Limits withHeapLimit(double fraction) {
    return new Limits(maxBodyBytes, maxBulkOps, maxConcurrentSearches, maxConcurrentWrites,
        queueTimeoutMillis, maxResultWindow, maxNumCandidates, maxHnswM, maxEfConstruction,
        maxIvfNlist, fraction, expensivePerMinute, requestsPerMinute, requestTimeoutSeconds,
        benchTimeoutMillis, benchMaxN, benchMaxDims, benchMaxValues, benchMaxQueries,
        benchMaxConfigs, explorerMaxPoints);
  }

  /** The limits as reported by {@code /_bench/_defaults} and {@code /_stats}. */
  Map<String, Object> describe() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("scope", "per_process");
    m.put("max_body_bytes", maxBodyBytes);
    m.put("max_bulk_ops", maxBulkOps);
    m.put("max_concurrent_searches", maxConcurrentSearches);
    m.put("max_concurrent_writes", maxConcurrentWrites);
    m.put("queue_timeout_ms", queueTimeoutMillis);
    m.put("max_result_window", maxResultWindow);
    m.put("max_num_candidates", maxNumCandidates);
    m.put("max_hnsw_m", maxHnswM);
    m.put("max_ef_construction", maxEfConstruction);
    m.put("max_ivf_nlist", maxIvfNlist);
    m.put("heap_limit", heapLimit);
    m.put("expensive_per_minute", expensivePerMinute);
    m.put("requests_per_minute", requestsPerMinute);
    m.put("request_timeout_s", requestTimeoutSeconds);
    m.put("bench_timeout_ms", benchTimeoutMillis);
    return m;
  }
}
