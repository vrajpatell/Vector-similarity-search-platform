package io.vse.es;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.vse.core.VectorSimilarity;
import io.vse.engine.Document;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Minimal, dependency free Elasticsearch client covering what the comparison tooling needs:
 * {@code dense_vector} index creation (hnsw / int8_hnsw / int4_hnsw / bbq_hnsw / flat), bulk
 * indexing and approximate kNN search with optional filters.
 */
public final class ElasticsearchClient {

  private final URI base;
  private final HttpClient http;
  private final ObjectMapper json = new ObjectMapper();
  private final String authHeader;

  public ElasticsearchClient(String baseUrl, String apiKey) {
    this(baseUrl, apiKey == null || apiKey.isBlank() ? null : "ApiKey " + apiKey, true);
  }

  private ElasticsearchClient(String baseUrl, String authHeader, boolean unused) {
    this.base = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    this.authHeader = authHeader;
  }

  /**
   * A client for a vse server, whose document, bulk and search APIs accept the same requests.
   * {@code bearerToken} may be null for a server in open mode.
   */
  public static ElasticsearchClient forVse(String baseUrl, String bearerToken) {
    return new ElasticsearchClient(baseUrl,
        bearerToken == null || bearerToken.isBlank() ? null : "Bearer " + bearerToken, true);
  }

  /** Sends a JSON request and returns the parsed response; throws on a status of 300 or more. */
  public JsonNode request(String method, String path, String jsonBody) throws IOException {
    return send(method, path, jsonBody, "application/json");
  }

  public record Hit(String id, float score) {}

  public JsonNode info() throws IOException {
    return send("GET", "", null, "application/json");
  }

  public boolean ping() {
    try {
      info();
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  /**
   * Creates an index with a {@code dense_vector} field {@code vector}, a {@code text} field and
   * keyword fields for each name in {@code keywordFields}.
   *
   * @param indexType Elasticsearch {@code index_options.type}: hnsw, int8_hnsw, int4_hnsw,
   *     bbq_hnsw, flat, int8_flat...
   */
  public void createIndex(String index, int dims, VectorSimilarity similarity, String indexType,
                          int m, int efConstruction, List<String> keywordFields) throws IOException {
    ObjectNode body = json.createObjectNode();
    body.putObject("settings").put("number_of_shards", 1).put("number_of_replicas", 0)
        .put("refresh_interval", "-1");
    ObjectNode props = body.putObject("mappings").putObject("properties");
    ObjectNode vec = props.putObject("vector");
    vec.put("type", "dense_vector").put("dims", dims).put("index", true)
        .put("similarity", similarity.esName());
    ObjectNode opts = vec.putObject("index_options").put("type", indexType);
    if (indexType.endsWith("hnsw")) {
      opts.put("m", m).put("ef_construction", efConstruction);
    }
    props.putObject("text").put("type", "text");
    for (String f : keywordFields) {
      props.putObject(f).put("type", "keyword");
    }
    send("PUT", index, json.writeValueAsString(body), "application/json");
  }

  public void deleteIndexIfExists(String index) throws IOException {
    try {
      send("DELETE", index, null, "application/json");
    } catch (EsException e) {
      if (e.status != 404) {
        throw e;
      }
    }
  }

  public void bulkIndex(String index, List<Document> docs) throws IOException {
    StringBuilder sb = new StringBuilder(docs.size() * 256);
    for (Document d : docs) {
      sb.append("{\"index\":{\"_index\":").append(json.writeValueAsString(index))
          .append(",\"_id\":").append(json.writeValueAsString(d.id())).append("}}\n");
      ObjectNode src = json.createObjectNode();
      if (d.vector() != null) {
        ArrayNode arr = src.putArray("vector");
        for (float f : d.vector()) {
          arr.add(f);
        }
      }
      if (d.text() != null) {
        src.put("text", d.text());
      }
      for (Map.Entry<String, Object> f : d.fields().entrySet()) {
        src.set(f.getKey(), json.valueToTree(f.getValue()));
      }
      sb.append(json.writeValueAsString(src)).append('\n');
    }
    JsonNode resp = send("POST", index + "/_bulk", sb.toString(), "application/x-ndjson");
    if (resp.path("errors").asBoolean(false)) {
      throw new IOException("bulk had errors: " + resp.path("items").get(0));
    }
  }

  public void refresh(String index) throws IOException {
    send("POST", index + "/_refresh", null, "application/json");
  }

  public void forceMerge(String index, int maxSegments) throws IOException {
    send("POST", index + "/_forcemerge?max_num_segments=" + maxSegments, null, "application/json");
  }

  /** Approximate kNN; {@code filter} is optional Elasticsearch query DSL. */
  public List<Hit> knn(String index, float[] query, int k, int numCandidates, JsonNode filter)
      throws IOException {
    ObjectNode body = json.createObjectNode();
    ObjectNode knn = body.putObject("knn");
    knn.put("field", "vector").put("k", k).put("num_candidates", numCandidates);
    ArrayNode qv = knn.putArray("query_vector");
    for (float f : query) {
      qv.add(f);
    }
    if (filter != null) {
      knn.set("filter", filter);
    }
    body.put("size", k);
    body.put("_source", false);
    JsonNode resp = send("POST", index + "/_search", json.writeValueAsString(body), "application/json");
    List<Hit> hits = new ArrayList<>(k);
    for (JsonNode h : resp.path("hits").path("hits")) {
      hits.add(new Hit(h.get("_id").asText(), (float) h.get("_score").asDouble()));
    }
    return hits;
  }

  private JsonNode send(String method, String path, String body, String contentType)
      throws IOException {
    HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path))
        .timeout(Duration.ofMinutes(5))
        .header("Content-Type", contentType)
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    if (authHeader != null) {
      b.header("Authorization", authHeader);
    }
    try {
      HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
      if (r.statusCode() >= 300) {
        throw new EsException(r.statusCode(), r.body());
      }
      return r.body().isEmpty() ? json.createObjectNode() : json.readTree(r.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted", e);
    }
  }

  public static final class EsException extends IOException {
    final int status;

    EsException(int status, String body) {
      super("elasticsearch returned " + status + ": "
          + (body.length() > 500 ? body.substring(0, 500) + "..." : body));
      this.status = status;
    }
  }
}
