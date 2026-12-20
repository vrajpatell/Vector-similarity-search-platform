package io.vse.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.vse.core.FilterStrategy;
import io.vse.core.SearchParams;
import io.vse.engine.Document;
import io.vse.search.Filter;
import io.vse.search.KnnQuery;
import io.vse.search.SearchRequest;
import io.vse.search.SearchRequest.Fusion;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Translates the Elasticsearch-flavoured JSON DSL into engine requests. */
public final class RequestParser {

  private final ObjectMapper json;

  public RequestParser(ObjectMapper json) {
    this.json = json;
  }

  /**
   * Parses a document source. {@code vector} and {@code text} are reserved; every other top level
   * key becomes a filterable metadata field.
   */
  public Document document(String id, JsonNode source) {
    if (source == null || !source.isObject()) {
      throw new IllegalArgumentException("document source must be a JSON object");
    }
    float[] vector = source.has("vector") ? vector(source.get("vector"), "vector") : null;
    String text = source.hasNonNull("text") ? source.get("text").asText() : null;
    Map<String, Object> fields = new LinkedHashMap<>();
    for (Iterator<Map.Entry<String, JsonNode>> it = source.fields(); it.hasNext(); ) {
      Map.Entry<String, JsonNode> e = it.next();
      if (e.getKey().equals("vector") || e.getKey().equals("text")) {
        continue;
      }
      if (e.getValue().isObject()) {
        throw new IllegalArgumentException("field [" + e.getKey()
            + "]: nested objects are not supported; use scalars or arrays of scalars");
      }
      fields.put(e.getKey(), json.convertValue(e.getValue(), Object.class));
    }
    return new Document(id, vector, text, fields);
  }

  public static float[] vector(JsonNode node, String name) {
    if (node == null || !node.isArray() || node.isEmpty()) {
      throw new IllegalArgumentException("[" + name + "] must be a non-empty array of numbers");
    }
    float[] v = new float[node.size()];
    for (int i = 0; i < v.length; i++) {
      JsonNode x = node.get(i);
      if (!x.isNumber()) {
        throw new IllegalArgumentException("[" + name + "] element " + i + " is not a number");
      }
      v[i] = x.floatValue();
    }
    return v;
  }

  public SearchRequest search(JsonNode body) {
    if (body == null || body.isMissingNode() || body.isNull()) {
      throw new IllegalArgumentException("search body is required");
    }
    int size = body.path("size").asInt(-1);
    List<Filter> filters = new ArrayList<>();
    if (body.has("filter")) {
      filters.add(filter(body.get("filter")));
    }

    KnnQuery knn = null;
    if (body.has("knn")) {
      JsonNode k = body.get("knn");
      JsonNode vec = k.has("query_vector") ? k.get("query_vector") : k.get("vector");
      int kk = k.path("k").asInt(size > 0 ? size : 10);
      SearchParams defaults = SearchParams.defaults(kk);
      SearchParams params = new SearchParams(
          k.path("num_candidates").asInt(defaults.numCandidates()),
          k.has("nprobe") ? k.get("nprobe").asInt() : null,
          k.has("filter_strategy") ? FilterStrategy.parse(k.get("filter_strategy").asText())
              : FilterStrategy.AUTO,
          k.has("oversample") ? (float) k.get("oversample").asDouble() : null);
      knn = new KnnQuery(vector(vec, "knn.query_vector"), kk, params);
      if (k.has("filter")) {
        filters.add(filter(k.get("filter")));
      }
    }

    String text = null;
    if (body.has("query")) {
      text = matchText(body.get("query"));
    }

    Fusion fusion = null;
    JsonNode rank = body.path("rank");
    if (rank.has("rrf")) {
      JsonNode r = rank.get("rrf");
      fusion = new Fusion.Rrf(r.path("rank_constant").asInt(60),
          r.path("rank_window_size").asInt(r.path("window_size").asInt(Math.max(100, size))));
    } else if (rank.has("linear")) {
      JsonNode l = rank.get("linear");
      fusion = new Fusion.Linear((float) l.path("vector_weight").asDouble(0.5),
          (float) l.path("text_weight").asDouble(0.5),
          l.path("rank_window_size").asInt(l.path("window_size").asInt(Math.max(100, size))));
    }

    Filter filter = switch (filters.size()) {
      case 0 -> null;
      case 1 -> filters.get(0);
      default -> new Filter.Bool(filters, null, null);
    };
    boolean source = !body.has("_source") || body.get("_source").asBoolean(true);
    return new SearchRequest(knn, text, filter, size, fusion, source);
  }

  private static String matchText(JsonNode q) {
    JsonNode match = q.get("match");
    if (match == null || !match.isObject() || match.size() != 1) {
      throw new IllegalArgumentException("[query] supports {\"match\": {\"text\": \"...\"}}");
    }
    Map.Entry<String, JsonNode> e = match.fields().next();
    if (!e.getKey().equals("text")) {
      throw new IllegalArgumentException("[match] is only supported on the [text] field");
    }
    JsonNode v = e.getValue();
    return v.isObject() ? v.path("query").asText() : v.asText();
  }

  public Filter filter(JsonNode node) {
    if (node.isArray()) {
      List<Filter> must = new ArrayList<>();
      node.forEach(n -> must.add(filter(n)));
      return new Filter.Bool(must, null, null);
    }
    if (!node.isObject() || node.size() != 1) {
      throw new IllegalArgumentException("a filter must be an object with exactly one key: " + node);
    }
    Map.Entry<String, JsonNode> clause = node.fields().next();
    JsonNode body = clause.getValue();
    return switch (clause.getKey()) {
      case "term" -> {
        Map.Entry<String, JsonNode> f = single(body, "term");
        JsonNode v = f.getValue().isObject() ? f.getValue().get("value") : f.getValue();
        yield new Filter.Term(f.getKey(), json.convertValue(v, Object.class));
      }
      case "terms" -> {
        Map.Entry<String, JsonNode> f = single(body, "terms");
        if (!f.getValue().isArray()) {
          throw new IllegalArgumentException("[terms] expects an array of values");
        }
        List<Object> values = new ArrayList<>();
        f.getValue().forEach(v -> values.add(json.convertValue(v, Object.class)));
        yield new Filter.Terms(f.getKey(), values);
      }
      case "range" -> {
        Map.Entry<String, JsonNode> f = single(body, "range");
        JsonNode r = f.getValue();
        yield new Filter.Range(f.getKey(), num(r, "gte"), num(r, "gt"), num(r, "lte"), num(r, "lt"));
      }
      case "exists" -> new Filter.Exists(body.path("field").asText());
      case "bool" -> {
        List<Filter> must = list(body.get("must"));
        must.addAll(list(body.get("filter")));
        yield new Filter.Bool(must, list(body.get("should")), list(body.get("must_not")));
      }
      default -> throw new IllegalArgumentException("unsupported filter [" + clause.getKey() + "]");
    };
  }

  private List<Filter> list(JsonNode n) {
    List<Filter> out = new ArrayList<>();
    if (n == null) {
      return out;
    }
    if (n.isArray()) {
      n.forEach(x -> out.add(filter(x)));
    } else {
      out.add(filter(n));
    }
    return out;
  }

  private static Double num(JsonNode n, String key) {
    return n.has(key) ? n.get(key).asDouble() : null;
  }

  private static Map.Entry<String, JsonNode> single(JsonNode body, String clause) {
    if (body == null || !body.isObject() || body.size() != 1) {
      throw new IllegalArgumentException("[" + clause + "] expects exactly one field");
    }
    return body.fields().next();
  }

  public ObjectNode object() {
    return json.createObjectNode();
  }
}
