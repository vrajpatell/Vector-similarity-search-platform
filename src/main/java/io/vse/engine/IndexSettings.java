package io.vse.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.vse.core.VectorIndex;
import io.vse.core.VectorSimilarity;
import io.vse.index.FlatIndex;
import io.vse.index.hnsw.HnswConfig;
import io.vse.index.hnsw.HnswIndex;
import io.vse.index.ivf.IvfConfig;
import io.vse.index.ivf.IvfIndex;
import io.vse.storage.Durability;
import java.util.Locale;

/** Immutable per-index configuration, persisted as {@code settings.json}. */
public record IndexSettings(int dims, VectorSimilarity similarity, IndexType type,
                            HnswConfig hnsw, IvfConfig ivf, Durability durability) {

  public enum IndexType { FLAT, HNSW, IVF }

  public IndexSettings {
    if (dims <= 0 || dims > 4096) {
      throw new IllegalArgumentException("dims must be in [1, 4096], got " + dims);
    }
    if (similarity == null) {
      similarity = VectorSimilarity.COSINE;
    }
    if (type == null) {
      type = IndexType.HNSW;
    }
    if (hnsw == null) {
      hnsw = HnswConfig.DEFAULT;
    }
    if (ivf == null) {
      ivf = IvfConfig.of(256, 16, IvfConfig.Quantization.NONE, Math.max(1, dims / 8));
    }
    if (durability == null) {
      durability = Durability.REQUEST;
    }
  }

  public static IndexSettings hnsw(int dims, VectorSimilarity similarity) {
    return new IndexSettings(dims, similarity, IndexType.HNSW, null, null, null);
  }

  public VectorIndex newVectorIndex() {
    return switch (type) {
      case FLAT -> new FlatIndex(dims, similarity);
      case HNSW -> new HnswIndex(dims, similarity, hnsw);
      case IVF -> new IvfIndex(dims, similarity, ivf);
    };
  }

  /**
   * Parses Elasticsearch-flavoured settings:
   *
   * <pre>{@code
   * {"dims": 384, "similarity": "cosine", "durability": "request",
   *  "index": {"type": "hnsw", "m": 16, "ef_construction": 100}}
   * {"dims": 384, "index": {"type": "ivf", "nlist": 256, "nprobe": 16,
   *                         "quantization": "pq", "pq_m": 48, "oversample": 4}}
   * }</pre>
   */
  public static IndexSettings fromJson(JsonNode n) {
    if (n == null || !n.has("dims")) {
      throw new IllegalArgumentException("[dims] is required");
    }
    int dims = n.get("dims").asInt();
    VectorSimilarity sim = n.has("similarity")
        ? VectorSimilarity.parse(n.get("similarity").asText()) : VectorSimilarity.COSINE;
    Durability durability = n.has("durability")
        ? Durability.parse(n.get("durability").asText()) : Durability.REQUEST;
    JsonNode idx = n.path("index");
    IndexType type = idx.has("type")
        ? IndexType.valueOf(idx.get("type").asText().toUpperCase(Locale.ROOT)) : IndexType.HNSW;
    HnswConfig hnsw = new HnswConfig(
        idx.path("m").asInt(HnswConfig.DEFAULT.m()),
        idx.path("ef_construction").asInt(HnswConfig.DEFAULT.efConstruction()),
        idx.path("exact_selectivity").asDouble(HnswConfig.DEFAULT.exactSelectivity()),
        idx.path("two_hop_selectivity").asDouble(HnswConfig.DEFAULT.twoHopSelectivity()),
        idx.path("exact_cost_ratio").asDouble(HnswConfig.DEFAULT.exactCostRatio()));
    int nlist = idx.path("nlist").asInt(256);
    IvfConfig ivf = new IvfConfig(
        nlist,
        idx.path("nprobe").asInt(16),
        idx.has("quantization") ? IvfConfig.Quantization.parse(idx.get("quantization").asText())
            : IvfConfig.Quantization.NONE,
        idx.path("pq_m").asInt(Math.max(1, dims / 8)),
        idx.path("training_threshold").asInt(Math.max(1_000, nlist * 32)),
        (float) idx.path("oversample").asDouble(3.0),
        idx.path("kmeans_iterations").asInt(10));
    return new IndexSettings(dims, sim, type, hnsw, ivf, durability);
  }

  public ObjectNode toJson(ObjectMapper mapper) {
    ObjectNode n = mapper.createObjectNode();
    n.put("dims", dims);
    n.put("similarity", similarity.esName());
    n.put("durability", durability.name().toLowerCase(Locale.ROOT));
    ObjectNode idx = n.putObject("index");
    idx.put("type", type.name().toLowerCase(Locale.ROOT));
    switch (type) {
      case HNSW -> {
        idx.put("m", hnsw.m());
        idx.put("ef_construction", hnsw.efConstruction());
        idx.put("exact_selectivity", hnsw.exactSelectivity());
        idx.put("two_hop_selectivity", hnsw.twoHopSelectivity());
        idx.put("exact_cost_ratio", hnsw.exactCostRatio());
      }
      case IVF -> {
        idx.put("nlist", ivf.nlist());
        idx.put("nprobe", ivf.nprobe());
        idx.put("quantization", ivf.quantization().name().toLowerCase(Locale.ROOT));
        idx.put("pq_m", ivf.pqM());
        idx.put("training_threshold", ivf.trainingThreshold());
        idx.put("oversample", ivf.oversample());
        idx.put("kmeans_iterations", ivf.kmeansIterations());
      }
      case FLAT -> { }
    }
    return n;
  }
}
