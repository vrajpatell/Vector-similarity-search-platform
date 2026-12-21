package io.vse.server;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-client token buckets: {@code perMinute} tokens refill continuously, with a burst of the same
 * size. The client table is bounded: when it is full, buckets idle for a full minute are evicted
 * first, and if none are idle, unknown clients share one overflow bucket, so a flood of new
 * addresses cannot exhaust memory.
 */
final class RateLimiter {

  private static final int MAX_CLIENTS = 10_000;
  private static final String OVERFLOW = "\u0000overflow";

  private final double perNano;
  private final double burst;
  private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

  private static final class Bucket {
    double tokens;
    long last;

    Bucket(double tokens, long now) {
      this.tokens = tokens;
      this.last = now;
    }
  }

  RateLimiter(int perMinute) {
    this.burst = perMinute;
    this.perNano = perMinute / 60e9;
  }

  boolean enabled() {
    return burst > 0;
  }

  /** Takes one token; returns 0 if allowed, else the seconds until one is available. */
  long acquire(String client, long nowNanos) {
    if (!enabled()) {
      return 0;
    }
    String key = client;
    if (!buckets.containsKey(key) && buckets.size() >= MAX_CLIENTS) {
      evictIdle(nowNanos);
      if (buckets.size() >= MAX_CLIENTS) {
        key = OVERFLOW;
      }
    }
    Bucket b = buckets.computeIfAbsent(key, k -> new Bucket(burst, nowNanos));
    synchronized (b) {
      b.tokens = Math.min(burst, b.tokens + (nowNanos - b.last) * perNano);
      b.last = nowNanos;
      if (b.tokens >= 1) {
        b.tokens -= 1;
        return 0;
      }
      return Math.max(1, (long) Math.ceil((1 - b.tokens) / perNano / 1e9));
    }
  }

  private void evictIdle(long nowNanos) {
    for (Iterator<Map.Entry<String, Bucket>> it = buckets.entrySet().iterator(); it.hasNext(); ) {
      Bucket b = it.next().getValue();
      synchronized (b) {
        if (nowNanos - b.last > 60_000_000_000L) {
          it.remove();
        }
      }
    }
  }

  int clients() {
    return buckets.size();
  }
}
