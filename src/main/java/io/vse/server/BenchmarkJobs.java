package io.vse.server;

import io.vse.bench.BenchmarkRunner;
import io.vse.bench.BenchmarkSpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs benchmark specs submitted through the web testing ground, one at a time on a dedicated
 * thread, and keeps the last few results so the UI can poll for progress and partial rows.
 */
final class BenchmarkJobs implements AutoCloseable {

  private static final int RETAINED = 20;
  private static final System.Logger LOG = System.getLogger(BenchmarkJobs.class.getName());

  static final class Job {
    final String id = UUID.randomUUID().toString().substring(0, 8);
    final BenchmarkSpec spec;
    final long createdAt = System.currentTimeMillis();
    final List<BenchmarkRunner.Row> rows = new CopyOnWriteArrayList<>();
    final AtomicBoolean cancel = new AtomicBoolean();
    final AtomicBoolean timedOut = new AtomicBoolean();
    volatile String status = "queued";
    volatile String phase = "waiting";
    volatile double progress;
    volatile String error;
    volatile long startedAt;
    volatile long finishedAt;

    Job(BenchmarkSpec spec) {
      this.spec = spec;
    }

    boolean active() {
      return status.equals("queued") || status.equals("running");
    }
  }

  private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "benchmark-runner");
    t.setDaemon(true);
    return t;
  });
  private final LinkedHashMap<String, Job> jobs = new LinkedHashMap<>();
  private final long timeoutMillis;
  private final java.util.concurrent.ScheduledExecutorService watchdog =
      Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "benchmark-watchdog");
        t.setDaemon(true);
        return t;
      });

  BenchmarkJobs() {
    this(15 * 60_000L);
  }

  /** Jobs running longer than {@code timeoutMillis} are cancelled and marked timed out. */
  BenchmarkJobs(long timeoutMillis) {
    this.timeoutMillis = timeoutMillis;
  }

  synchronized Job submit(BenchmarkSpec spec) {
    for (Job j : jobs.values()) {
      if (j.active()) {
        throw new IllegalStateException("benchmark [" + j.id + "] is still running; wait for it "
            + "or cancel it first");
      }
    }
    Job job = new Job(spec);
    jobs.put(job.id, job);
    while (jobs.size() > RETAINED) {
      jobs.remove(jobs.keySet().iterator().next());
    }
    executor.submit(() -> run(job));
    return job;
  }

  private void run(Job job) {
    job.status = "running";
    job.startedAt = System.currentTimeMillis();
    var timer = watchdog.schedule(() -> {
      job.timedOut.set(true);
      job.cancel.set(true);
    }, timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
    try {
      BenchmarkRunner.synthetic(job.spec, new BenchmarkRunner.Listener() {
        @Override
        public void phase(String description, double progress) {
          job.phase = description;
          job.progress = progress;
        }

        @Override
        public void row(BenchmarkRunner.Row row) {
          job.rows.add(row);
        }
      }, job.cancel::get).run();
      job.status = "done";
      job.progress = 1.0;
    } catch (CancellationException e) {
      job.status = job.timedOut.get() ? "timed_out" : "cancelled";
      if (job.timedOut.get()) {
        job.error = "exceeded the " + timeoutMillis + " ms benchmark time limit";
      }
    } catch (OutOfMemoryError e) {
      // The job's data is unreachable once we return, so the heap recovers; say why it stopped.
      job.status = "failed";
      job.error = "out of memory: lower n, dims or the number of configurations";
    } catch (Throwable e) {
      LOG.log(System.Logger.Level.WARNING, "benchmark " + job.id + " failed", e);
      job.status = "failed";
      job.error = String.valueOf(e);
    } finally {
      timer.cancel(false);
      job.finishedAt = System.currentTimeMillis();
    }
  }

  /** Returns the job, or null when no retained job has this id. */
  synchronized Job get(String id) {
    return jobs.get(id);
  }

  synchronized List<Job> all() {
    List<Job> out = new ArrayList<>(jobs.values());
    java.util.Collections.reverse(out);
    return out;
  }

  static Map<String, Object> view(Job j, boolean withRows) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", j.id);
    m.put("status", j.status);
    m.put("phase", j.phase);
    m.put("progress", j.progress);
    m.put("data", j.spec.describeData());
    m.put("created_at", j.createdAt);
    m.put("elapsed_ms", j.startedAt == 0 ? 0
        : (j.finishedAt == 0 ? System.currentTimeMillis() : j.finishedAt) - j.startedAt);
    m.put("rows_completed", j.rows.size());
    if (j.error != null) {
      m.put("error", j.error);
    }
    if (withRows) {
      m.put("spec", j.spec);
      m.put("rows", j.rows);
    }
    return m;
  }

  @Override
  public void close() {
    synchronized (this) {
      jobs.values().forEach(j -> j.cancel.set(true));
    }
    executor.shutdownNow();
    watchdog.shutdownNow();
  }
}
