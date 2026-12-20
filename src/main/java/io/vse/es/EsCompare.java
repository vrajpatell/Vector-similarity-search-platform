package io.vse.es;

import io.vse.bench.Datasets;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorSimilarity;
import io.vse.engine.Document;
import io.vse.index.hnsw.HnswConfig;
import io.vse.index.hnsw.HnswIndex;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Indexes the same data set into Elasticsearch and into this engine's HNSW, then reports recall
 * (against exact ground truth) and latency for both. Useful for validating the implementation
 * against a production system and for tuning {@code m} / {@code ef_construction} /
 * {@code num_candidates} before rolling changes out.
 *
 * <pre>
 *   docker compose up -d elasticsearch
 *   java -cp target/vse.jar io.vse.es.EsCompare --es http://localhost:9200 --n 20000 --dims 128 \
 *        --index-type int8_hnsw
 * </pre>
 */
public final class EsCompare {

  private EsCompare() {}

  public static void main(String[] args) throws Exception {
    String url = arg(args, "--es", System.getenv().getOrDefault("ES_URL", "http://localhost:9200"));
    int n = Integer.parseInt(arg(args, "--n", "20000"));
    int dims = Integer.parseInt(arg(args, "--dims", "128"));
    int nq = Integer.parseInt(arg(args, "--queries", "200"));
    int k = Integer.parseInt(arg(args, "--k", "10"));
    int numCandidates = Integer.parseInt(arg(args, "--num-candidates", "100"));
    String indexType = arg(args, "--index-type", "hnsw");
    VectorSimilarity sim = VectorSimilarity.parse(arg(args, "--similarity", "cosine"));
    String index = "vse-compare";

    ElasticsearchClient es = new ElasticsearchClient(url, System.getenv("ES_API_KEY"));
    System.out.println("elasticsearch: " + es.info().path("version").path("number").asText());

    float[][] all = Datasets.gaussianMixture(n + nq, dims, Math.max(10, n / 500), Float.parseFloat(arg(args, "--spread", "1.5")), 42);
    float[][] base = Arrays.copyOfRange(all, 0, n);
    float[][] queries = Arrays.copyOfRange(all, n, n + nq);
    List<List<ScoredDoc>> truth = Datasets.groundTruth(base, queries, k, sim);

    // --- Elasticsearch
    es.deleteIndexIfExists(index);
    es.createIndex(index, dims, sim, indexType, 16, 100, List.of("bucket"));
    long t0 = System.nanoTime();
    for (int from = 0; from < n; from += 1_000) {
      List<Document> batch = new ArrayList<>();
      for (int i = from; i < Math.min(n, from + 1_000); i++) {
        batch.add(new Document(Integer.toString(i), base[i], null, Map.of("bucket", "b" + (i % 10))));
      }
      es.bulkIndex(index, batch);
    }
    es.refresh(index);
    es.forceMerge(index, 1);
    double esBuild = (System.nanoTime() - t0) / 1e9;
    double esRecall = 0;
    long[] esLat = new long[nq];
    for (int q = 0; q < nq; q++) {
      long s = System.nanoTime();
      List<ElasticsearchClient.Hit> hits = es.knn(index, queries[q], k, numCandidates, null);
      esLat[q] = System.nanoTime() - s;
      Set<Integer> found = new HashSet<>();
      hits.forEach(h -> found.add(Integer.parseInt(h.id())));
      esRecall += truth.get(q).stream().filter(d -> found.contains(d.ord())).count() / (double) k;
    }
    esRecall /= nq;

    // --- this engine
    HnswIndex hnsw = new HnswIndex(dims, sim, HnswConfig.of(16, 100));
    t0 = System.nanoTime();
    IntStream.range(0, n).parallel().forEach(i -> hnsw.add(i, base[i]));
    double vseBuild = (System.nanoTime() - t0) / 1e9;
    double vseRecall = 0;
    long[] vseLat = new long[nq];
    SearchParams params = SearchParams.defaults(k).withNumCandidates(numCandidates);
    for (int q = 0; q < nq; q++) {
      long s = System.nanoTime();
      TopDocs td = hnsw.search(queries[q], k, params, null);
      vseLat[q] = System.nanoTime() - s;
      vseRecall += io.vse.index.ExactSearch.recall(td.hits(), truth.get(q));
    }
    vseRecall /= nq;

    Arrays.sort(esLat);
    Arrays.sort(vseLat);
    System.out.printf(Locale.ROOT, "%n| engine | index | build s | recall@%d | p50 ms | p99 ms |%n", k);
    System.out.println("|---|---|---:|---:|---:|---:|");
    System.out.printf(Locale.ROOT, "| elasticsearch | %s (m=16, efc=100, nc=%d) | %.1f | %.3f | %.2f | %.2f |%n",
        indexType, numCandidates, esBuild, esRecall, esLat[nq / 2] / 1e6, esLat[nq * 99 / 100] / 1e6);
    System.out.printf(Locale.ROOT, "| vse | hnsw (m=16, efc=100, ef=%d) | %.1f | %.3f | %.2f | %.2f |%n",
        numCandidates, vseBuild, vseRecall, vseLat[nq / 2] / 1e6, vseLat[nq * 99 / 100] / 1e6);
    System.out.println("\nnote: Elasticsearch latency includes HTTP + JSON round trips; vse is in-process.");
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
