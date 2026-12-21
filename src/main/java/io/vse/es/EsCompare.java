package io.vse.es;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.vse.bench.Datasets;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorSimilarity;
import io.vse.engine.Document;
import io.vse.index.ExactSearch;
import io.vse.index.hnsw.HnswConfig;
import io.vse.index.hnsw.HnswIndex;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

/**
 * Indexes the same data set into Elasticsearch and into this engine, then reports recall
 * (against exact ground truth) and latency for each.
 *
 * <p>Latency is only comparable along equivalent paths. With {@code --vse URL} the same HTTP
 * client sends the same {@code _bulk} and {@code knn} {@code _search} requests to a running vse
 * server, at each requested concurrency after the same warm-up, so both rows include HTTP and JSON. The
 * in-process row measures the library call alone. It is a reference, not a comparison with
 * Elasticsearch.
 *
 * <pre>
 *   docker compose up -d elasticsearch
 *   java -jar target/vse.jar --data /tmp/vse-compare &amp;
 *   java -cp target/vse.jar io.vse.es.EsCompare --es http://localhost:9200 \
 *        --vse http://localhost:9400 --n 20000 --dims 128 --json es-compare.json
 * </pre>
 *
 * Credentials come from the environment ({@code ES_API_KEY}, {@code VSE_API_KEY}), never from
 * arguments.
 */
public final class EsCompare {

  private EsCompare() {}

  /** One engine's measured row. */
  record Row(String engine, String path, String index, double buildSeconds, double recall,
      double p50Ms, double p95Ms, double p99Ms, double qps, int clients, int queries) {}

  public static void main(String[] args) throws Exception {
    String esUrl = arg(args, "--es", System.getenv().getOrDefault("ES_URL", "http://localhost:9200"));
    String vseUrl = arg(args, "--vse", null);
    int n = Integer.parseInt(arg(args, "--n", "20000"));
    int dims = Integer.parseInt(arg(args, "--dims", "128"));
    int nq = Integer.parseInt(arg(args, "--queries", "200"));
    int k = Integer.parseInt(arg(args, "--k", "10"));
    int numCandidates = Integer.parseInt(arg(args, "--num-candidates", "100"));
    String indexType = arg(args, "--index-type", "hnsw");
    VectorSimilarity sim = VectorSimilarity.parse(arg(args, "--similarity", "cosine"));
    String index = "vse-compare-" + UUID.randomUUID();
    int[] clients = Arrays.stream(arg(args, "--clients", "1").split(",", -1))
        .mapToInt(Integer::parseInt).distinct().toArray();
    if (k <= 0 || k > n || numCandidates < k
        || Arrays.stream(clients).anyMatch(c -> c < 1 || c > Math.min(64, nq))) {
      throw new IllegalArgumentException("Require 1 <= k <= min(n, num_candidates) and "
          + "1 <= clients <= min(64, queries)");
    }

    float[][] all = Datasets.gaussianMixture(n + nq, dims, Math.max(10, n / 500),
        Float.parseFloat(arg(args, "--spread", "1.5")), 42);
    float[][] base = Arrays.copyOfRange(all, 0, n);
    float[][] queries = Arrays.copyOfRange(all, n, n + nq);
    List<List<ScoredDoc>> truth = Datasets.groundTruth(base, queries, k, sim);
    List<Row> rows = new ArrayList<>();
    Map<String, Object> versions = new LinkedHashMap<>();

    if (!esUrl.equals("none")) {
      ElasticsearchClient es = new ElasticsearchClient(esUrl, System.getenv("ES_API_KEY"));
      String v = es.info().path("version").path("number").asText();
      versions.put("elasticsearch", v);
      System.out.println("elasticsearch: " + v);
      es.createIndex(index, dims, sim, indexType, 16, 100, List.of("bucket"));
      try {
        double build = load(es, index, base, true);
        for (int concurrency : clients) {
          rows.add(overHttp("elasticsearch", es, index, indexType + " (m=16, efc=100, nc="
              + numCandidates + ")", build, queries, truth, k, numCandidates, concurrency));
        }
      } finally {
        es.deleteIndexIfExists(index);
      }
    }

    if (vseUrl != null) {
      ElasticsearchClient vse = ElasticsearchClient.forVse(vseUrl, System.getenv("VSE_API_KEY"));
      String v = vse.info().path("version").path("number").asText();
      versions.put("vse", v);
      System.out.println("vse: " + v);
      vse.request("PUT", index, String.format(Locale.ROOT, "{\"dims\": %d, \"similarity\": \"%s\","
          + " \"index\": {\"type\": \"hnsw\", \"m\": 16, \"ef_construction\": 100}}",
          dims, sim.esName()));
      try {
        double build = load(vse, index, base, false);
        for (int concurrency : clients) {
          rows.add(overHttp("vse", vse, index, "hnsw" + " (m=16, efc=100, nc="
              + numCandidates + ")", build, queries, truth, k, numCandidates, concurrency));
        }
      } finally {
        vse.deleteIndexIfExists(index);
      }
    }

    rows.add(inProcess(base, queries, truth, sim, dims, k, numCandidates));

    System.out.printf(Locale.ROOT, "%n| engine | path | index | build s | recall@%d | p50 ms |"
        + " p95 ms | p99 ms | QPS | clients |%n", k);
    System.out.println("|---|---|---|---:|---:|---:|---:|---:|---:|---:|");
    for (Row r : rows) {
      System.out.printf(Locale.ROOT, "| %s | %s | %s | %.1f | %.3f | %.2f | %.2f | %.2f | %.0f | %d |%n",
          r.engine(), r.path(), r.index(), r.buildSeconds(), r.recall(), r.p50Ms(), r.p95Ms(),
          r.p99Ms(), r.qps(), r.clients());
    }
    System.out.println("\nHTTP rows send identical requests through the same client after the"
        + " same warm-up; the in-process row has no HTTP or JSON cost and is not comparable with"
        + " them.");
    String out = arg(args, "--json", null);
    if (out != null) {
      Map<String, Object> report = new LinkedHashMap<>();
      report.put("schema", "vse-es-compare/2");
      report.put("versions", versions);
      report.put("parameters", Map.of("n", n, "dims", dims, "queries", nq, "k", k,
          "num_candidates", numCandidates, "similarity", sim.esName(), "seed", 42, "clients", clients));
      report.put("rows", rows);
      Files.writeString(Path.of(out), new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
          .writeValueAsString(report));
    }
  }

  private static double load(ElasticsearchClient c, String index, float[][] base,
      boolean elasticsearch) throws Exception {
    long t0 = System.nanoTime();
    for (int from = 0; from < base.length; from += 1_000) {
      List<Document> batch = new ArrayList<>();
      for (int i = from; i < Math.min(base.length, from + 1_000); i++) {
        batch.add(new Document(Integer.toString(i), base[i], null, Map.of("bucket", "b" + (i % 10))));
      }
      c.bulkIndex(index, batch);
    }
    if (elasticsearch) {
      c.refresh(index);
      c.forceMerge(index, 1);
    } else {
      c.request("POST", index + "/_flush", null);
    }
    return (System.nanoTime() - t0) / 1e9;
  }

  private static Row overHttp(String engine, ElasticsearchClient c, String index, String label,
      double build, float[][] queries, List<List<ScoredDoc>> truth, int k, int numCandidates,
      int clients) throws Exception {
    int nq = queries.length;
    long[] lat = new long[nq];
    List<List<ElasticsearchClient.Hit>> results = new ArrayList<>();
    for (int i = 0; i < nq; i++) {
      results.add(new ArrayList<>());
    }
    double wall;
    try (var pool = Executors.newFixedThreadPool(clients)) {
      // Fixed work per pass, one outstanding request per worker. Exclude worker startup and
      // ground truth comparisons from wall time. Future.get propagates all request failures.
      wall = 0;
      for (int pass = 0; pass < 2; pass++) {
        boolean measure = pass == 1;
        CountDownLatch ready = new CountDownLatch(clients);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> tasks = new ArrayList<>();
        for (int i = 0; i < clients; i++) {
          int offset = i;
          tasks.add(pool.submit(() -> {
            ready.countDown();
            start.await();
            for (int q = offset; q < nq; q += clients) {
              long s = System.nanoTime();
              var hits = c.knn(index, queries[q], k, numCandidates, null);
              if (measure) {
                lat[q] = System.nanoTime() - s;
                results.get(q).addAll(hits);
              }
            }
            return null;
          }));
        }
        long t0;
        try {
          ready.await();
          t0 = System.nanoTime();
        } finally {
          start.countDown();
        }
        for (Future<?> task : tasks) {
          task.get();
        }
        wall = (System.nanoTime() - t0) / 1e9;
      }
    }
    double recall = 0;
    for (int q = 0; q < nq; q++) {
      Set<Integer> found = new HashSet<>();
      results.get(q).forEach(h -> found.add(Integer.parseInt(h.id())));
      if (found.size() != k || results.get(q).size() != k || lat[q] <= 0) {
        throw new IllegalStateException(engine + " incomplete results for query " + q);
      }
      recall += truth.get(q).stream().filter(d -> found.contains(d.ord())).count()
          / (double) Math.min(k, truth.get(q).size());
    }
    return row(engine, "HTTP", label, build, recall / nq, lat, nq / wall, clients);
  }

  private static Row inProcess(float[][] base, float[][] queries, List<List<ScoredDoc>> truth,
      VectorSimilarity sim, int dims, int k, int numCandidates) {
    HnswIndex hnsw = new HnswIndex(dims, sim, HnswConfig.of(16, 100));
    long t0 = System.nanoTime();
    IntStream.range(0, base.length).parallel().forEach(i -> hnsw.add(i, base[i]));
    double build = (System.nanoTime() - t0) / 1e9;
    SearchParams params = SearchParams.defaults(k).withNumCandidates(numCandidates);
    for (float[] q : queries) {
      hnsw.search(q, k, params, null);
    }
    int nq = queries.length;
    long[] lat = new long[nq];
    double recall = 0;
    t0 = System.nanoTime();
    for (int q = 0; q < nq; q++) {
      long s = System.nanoTime();
      TopDocs td = hnsw.search(queries[q], k, params, null);
      lat[q] = System.nanoTime() - s;
      recall += ExactSearch.recall(td.hits(), truth.get(q));
    }
    double wall = (System.nanoTime() - t0) / 1e9;
    return row("vse", "in-process", "hnsw (m=16, efc=100, ef=" + numCandidates + ")", build,
        recall / nq, lat, nq / wall, 1);
  }

  private static Row row(String engine, String path, String label, double build, double recall,
      long[] lat, double qps, int clients) {
    long[] s = lat.clone();
    Arrays.sort(s);
    return new Row(engine, path, label, build, recall, pct(s, 0.50), pct(s, 0.95), pct(s, 0.99), qps,
        clients, lat.length);
  }

  private static double pct(long[] sorted, double p) {
    return sorted[(int) Math.min(sorted.length - 1, Math.max(0, Math.ceil(sorted.length * p) - 1))]
        / 1e6;
  }

  private static String arg(String[] args, String name, String def) {
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals(name)) {
        return args[i + 1];
      }
    }
    return def;
  }
}
