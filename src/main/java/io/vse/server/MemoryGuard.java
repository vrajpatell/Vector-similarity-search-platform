package io.vse.server;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.List;
import java.util.function.DoubleSupplier;

/**
 * Heap circuit breaker. Uses each heap pool's usage <em>after its last collection</em>, which
 * measures live data rather than garbage that the next GC would free, and reports the fullest
 * pool. Falls back to current heap usage on collectors that do not expose collection usage.
 */
final class MemoryGuard {

  private final double limit;
  private volatile DoubleSupplier probe = MemoryGuard::liveHeapFraction;

  MemoryGuard(double limit) {
    this.limit = limit;
  }

  /** Test hook. */
  void setProbe(DoubleSupplier probe) {
    this.probe = probe;
  }

  /** Null if allowed, else why not. */
  String check() {
    if (limit >= 1) {
      return null;
    }
    double used = probe.getAsDouble();
    return used > limit ? String.format("heap usage after GC is %.0f%%, above the %.0f%% limit",
        used * 100, limit * 100) : null;
  }

  double current() {
    return probe.getAsDouble();
  }

  static double liveHeapFraction() {
    double worst = -1;
    List<MemoryPoolMXBean> pools = ManagementFactory.getMemoryPoolMXBeans();
    for (MemoryPoolMXBean p : pools) {
      if (p.getType() != MemoryType.HEAP || !p.isCollectionUsageThresholdSupported()) {
        continue;
      }
      MemoryUsage u = p.getCollectionUsage();
      if (u != null && u.getMax() > 0) {
        worst = Math.max(worst, (double) u.getUsed() / u.getMax());
      }
    }
    if (worst >= 0) {
      return worst;
    }
    MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
    return heap.getMax() > 0 ? (double) heap.getUsed() / heap.getMax() : 0;
  }
}
