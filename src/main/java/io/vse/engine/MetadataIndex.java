package io.vse.engine;

import io.vse.util.PostingList;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Inverted index over document metadata ({@code fields}), answering term, terms, range and exists
 * filters with ordinal sets.
 *
 * <ul>
 *   <li><b>Keyword postings</b>: field → normalized value → {@link PostingList}. Numbers are
 *       normalized so 42, 42.0 and "42" match one another (see {@link #keywordValues}).
 *   <li><b>Numeric postings</b>: field → {@code double} → {@link PostingList}, sorted, so a range
 *       filter visits only the values inside its bounds instead of every document. Only values that
 *       are JSON numbers are indexed here, which is exactly what the range filter matches.
 *   <li><b>Presence postings</b>: field → the documents whose value is not null.
 * </ul>
 *
 * <p>Postings are append-only: deletes and updates tombstone the old ordinal, and searches mask
 * tombstones out, as they always have. A force merge rebuilds the index from live documents.
 * All structures accept concurrent, out-of-order inserts.
 */
public final class MetadataIndex {

  private final ConcurrentHashMap<String, ConcurrentHashMap<String, PostingList>> keywords =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, ConcurrentSkipListMap<Double, PostingList>> numeric =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, PostingList> present = new ConcurrentHashMap<>();

  /** Indexes the metadata of the document at {@code ord}. */
  public void add(int ord, Map<String, Object> fields) {
    for (Map.Entry<String, Object> f : fields.entrySet()) {
      Object value = f.getValue();
      if (value == null) {
        continue;
      }
      String field = f.getKey();
      present.computeIfAbsent(field, k -> new PostingList()).add(ord);
      List<String> terms = keywordValues(value);
      if (!terms.isEmpty()) {
        ConcurrentHashMap<String, PostingList> byValue =
            keywords.computeIfAbsent(field, k -> new ConcurrentHashMap<>());
        for (String term : terms) {
          byValue.computeIfAbsent(term, k -> new PostingList()).add(ord);
        }
      }
      ConcurrentSkipListMap<Double, PostingList> sorted = null;
      for (Object x : values(value)) {
        if (x instanceof Number n) {
          double d = n.doubleValue();
          if (sorted == null) {
            sorted = numeric.computeIfAbsent(field, k -> new ConcurrentSkipListMap<>());
          }
          // -0.0 is stored as 0.0 so the sorted map orders it as == compares it. NaN sorts above
          // +Infinity and so falls outside every bounded range, as comparisons with NaN do.
          sorted.computeIfAbsent(d + 0.0, k -> new PostingList()).add(ord);
        }
      }
    }
  }

  /** Ordinals below {@code max} whose {@code field} holds a value matching {@code value}. */
  public BitSet term(String field, Object value, int max) {
    BitSet out = new BitSet(max);
    orTerm(out, field, value, max);
    return out;
  }

  /** ORs the ordinals below {@code max} that match {@code value} into {@code out}. */
  public void orTerm(BitSet out, String field, Object value, int max) {
    Map<String, PostingList> byValue = keywords.get(field);
    if (byValue == null) {
      return;
    }
    for (String key : keywordValues(value)) {
      PostingList list = byValue.get(key);
      if (list != null) {
        list.orInto(out, max);
      }
    }
  }

  /**
   * Ordinals below {@code max} with at least one numeric value in the range. Same semantics as
   * comparing every numeric value with {@code >=, >, <=, <}: a null bound is open, and a NaN bound
   * matches nothing.
   */
  public BitSet range(String field, Double gte, Double gt, Double lte, Double lt, int max) {
    BitSet out = new BitSet(max);
    ConcurrentSkipListMap<Double, PostingList> sorted = numeric.get(field);
    if (sorted == null || isNaN(gte) || isNaN(gt) || isNaN(lte) || isNaN(lt)) {
      return out;
    }
    if (gte == null && gt == null && lte == null && lt == null) {
      for (PostingList list : sorted.values()) { // every numeric value, NaN included
        list.orInto(out, max);
      }
      return out;
    }
    double lo = Double.NEGATIVE_INFINITY;
    boolean loInc = true;
    if (gte != null) {
      lo = gte + 0.0;
    }
    if (gt != null && (gt + 0.0 > lo || gt + 0.0 == lo)) {
      lo = gt + 0.0;
      loInc = false;
    }
    double hi = Double.POSITIVE_INFINITY;
    boolean hiInc = true;
    if (lte != null) {
      hi = lte + 0.0;
    }
    if (lt != null && (lt + 0.0 < hi || lt + 0.0 == hi)) {
      hi = lt + 0.0;
      hiInc = false;
    }
    if (lo > hi || (lo == hi && !(loInc && hiInc))) {
      return out;
    }
    ConcurrentNavigableMap<Double, PostingList> slice = sorted.subMap(lo, loInc, hi, hiInc);
    for (PostingList list : slice.values()) {
      list.orInto(out, max);
    }
    return out;
  }

  /** Ordinals below {@code max} whose {@code field} is present and not null. */
  public BitSet exists(String field, int max) {
    BitSet out = new BitSet(max);
    PostingList list = present.get(field);
    if (list != null) {
      list.orInto(out, max);
    }
    return out;
  }

  /** Memory accounting, reported under {@code metadata} in index stats. */
  public Map<String, Object> stats() {
    long[] kinds = new long[PostingList.Kind.values().length];
    long postingBytes = 0;
    long keyBytes = 0;
    long values = 0;
    for (ConcurrentHashMap<String, PostingList> byValue : keywords.values()) {
      keyBytes += 64 + 8L * byValue.size(); // map object + table slots
      for (Map.Entry<String, PostingList> e : byValue.entrySet()) {
        values++;
        keyBytes += 32 + stringBytes(e.getKey()); // node + key
        PostingList list = e.getValue();
        kinds[list.kind().ordinal()]++;
        postingBytes += list.estimatedBytes();
      }
    }
    long numericValues = 0;
    long numericBytes = 0;
    for (ConcurrentSkipListMap<Double, PostingList> sorted : numeric.values()) {
      for (PostingList list : sorted.values()) {
        numericValues++;
        numericBytes += 24 + 16 + 12 + list.estimatedBytes(); // node, boxed key, ~0.5 index node
      }
    }
    long presentBytes = 0;
    for (PostingList list : present.values()) {
      presentBytes += 32 + list.estimatedBytes();
    }
    Map<String, Object> keyword = new LinkedHashMap<>();
    keyword.put("fields", keywords.size());
    keyword.put("values", values);
    keyword.put("single", kinds[PostingList.Kind.SINGLE.ordinal()]);
    keyword.put("sparse", kinds[PostingList.Kind.SPARSE.ordinal()]);
    keyword.put("dense", kinds[PostingList.Kind.DENSE.ordinal()]);
    keyword.put("posting_bytes", postingBytes);
    keyword.put("dictionary_bytes", keyBytes);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("keyword", keyword);
    m.put("numeric", Map.of("fields", numeric.size(), "values", numericValues,
        "bytes", numericBytes));
    m.put("presence_bytes", presentBytes);
    m.put("estimated_bytes", postingBytes + keyBytes + numericBytes + presentBytes);
    return m;
  }

  public long estimatedBytes() {
    return ((Number) stats().get("estimated_bytes")).longValue();
  }

  private static long stringBytes(String s) {
    return 24 + 16 + ((s.length() + 7) & ~7L); // String + Latin-1 byte[] (UTF-16 doubles this)
  }

  private static boolean isNaN(Double d) {
    return d != null && d.isNaN();
  }

  static List<Object> values(Object v) {
    if (v == null) {
      return List.of();
    }
    if (v instanceof List<?> l) {
      return new ArrayList<>(l);
    }
    return List.of(v);
  }

  /** Normalizes scalar values to keyword terms, so 42, 42.0 and "42" all match each other. */
  static List<String> keywordValues(Object v) {
    List<String> out = new ArrayList<>();
    for (Object x : values(v)) {
      if (x instanceof Number n) {
        double d = n.doubleValue();
        out.add(d == Math.rint(d) && !Double.isInfinite(d) ? Long.toString((long) d)
            : Double.toString(d));
      } else if (x != null && !(x instanceof Map)) {
        out.add(x.toString());
      }
    }
    return out;
  }
}
