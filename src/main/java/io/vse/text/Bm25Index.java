package io.vse.text;

import io.vse.core.ScoredDoc;
import io.vse.util.NeighborQueue;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * An in-memory inverted index scored with Okapi BM25 (the default similarity of Lucene and
 * Elasticsearch). Postings are parallel primitive arrays (doc ordinal, term frequency) per term.
 */
public final class Bm25Index {

  private final float k1;
  private final float b;
  private final Analyzer analyzer = new Analyzer();
  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
  private final Map<String, Postings> postings = new HashMap<>();
  private int[] docLengths = new int[1024];
  private int maxOrd;
  private int docCount;
  private long totalLength;

  private static final class Postings {
    int[] docs = new int[4];
    int[] freqs = new int[4];
    int size;

    void add(int doc, int freq) {
      if (size == docs.length) {
        docs = Arrays.copyOf(docs, size * 2);
        freqs = Arrays.copyOf(freqs, size * 2);
      }
      docs[size] = doc;
      freqs[size] = freq;
      size++;
    }
  }

  public Bm25Index() {
    this(1.2f, 0.75f);
  }

  public Bm25Index(float k1, float b) {
    this.k1 = k1;
    this.b = b;
  }

  public void add(int ord, String text) {
    List<String> tokens = analyzer.analyze(text);
    if (tokens.isEmpty()) {
      return;
    }
    Map<String, Integer> tf = new HashMap<>();
    for (String t : tokens) {
      tf.merge(t, 1, Integer::sum);
    }
    lock.writeLock().lock();
    try {
      if (ord >= docLengths.length) {
        docLengths = Arrays.copyOf(docLengths, Math.max(ord + 1, docLengths.length * 2));
      }
      docLengths[ord] = tokens.size();
      maxOrd = Math.max(maxOrd, ord + 1);
      docCount++;
      totalLength += tokens.size();
      for (Map.Entry<String, Integer> e : tf.entrySet()) {
        postings.computeIfAbsent(e.getKey(), k -> new Postings()).add(ord, e.getValue());
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Scores documents containing any query term (OR semantics).
   *
   * @param filter if non-null only ordinals whose bit is set are returned
   */
  public List<ScoredDoc> search(String query, int k, BitSet filter) {
    LinkedHashSet<String> terms = new LinkedHashSet<>(analyzer.analyze(query));
    if (terms.isEmpty() || k <= 0) {
      return List.of();
    }
    lock.readLock().lock();
    try {
      if (docCount == 0) {
        return List.of();
      }
      float avgdl = totalLength / (float) docCount;
      float[] scores = new float[maxOrd];
      BitSet touched = new BitSet(maxOrd);
      for (String term : terms) {
        Postings p = postings.get(term);
        if (p == null) {
          continue;
        }
        double idf = Math.log(1 + (docCount - p.size + 0.5) / (p.size + 0.5));
        for (int i = 0; i < p.size; i++) {
          int doc = p.docs[i];
          if (filter != null && !filter.get(doc)) {
            continue;
          }
          float tf = p.freqs[i];
          float norm = k1 * (1 - b + b * docLengths[doc] / avgdl);
          scores[doc] += (float) (idf * (tf * (k1 + 1)) / (tf + norm));
          touched.set(doc);
        }
      }
      NeighborQueue top = new NeighborQueue(k + 1, false);
      for (int d = touched.nextSetBit(0); d >= 0; d = touched.nextSetBit(d + 1)) {
        top.insertWithOverflow(d, scores[d], k);
      }
      return top.drainDescending();
    } finally {
      lock.readLock().unlock();
    }
  }

  public int docCount() {
    lock.readLock().lock();
    try {
      return docCount;
    } finally {
      lock.readLock().unlock();
    }
  }

  public int termCount() {
    lock.readLock().lock();
    try {
      return postings.size();
    } finally {
      lock.readLock().unlock();
    }
  }
}
