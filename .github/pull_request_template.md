## What & why
<!-- One paragraph: the problem, and why this change is the right fix. Link the issue. -->

## How
<!-- The approach and the alternatives you considered. Reviewers in other time zones read this
     before the diff; make it possible to review asynchronously without a call. -->

## Evidence
- [ ] Tests added/updated (`mvn verify` passes)
- [ ] For search-quality or performance changes: before/after numbers from `io.vse.bench.ReportBench`
      or `io.vse.bench.Benchmark` (recall@k, QPS, p99, scored/query) on the same machine and data
      set, with the command used
- [ ] Latency comparisons with other engines use the same path (`EsCompare --vse`)
- [ ] For storage format changes: compatibility/migration notes

## Risk & rollout
<!-- What could break? Is it behind a setting? How would we notice and roll back? -->

## AI assistance
<!-- If AI tools generated a meaningful part of this change, say so. You remain the author:
     you have read every line, can explain it, and the tests/benchmarks above are yours. -->
