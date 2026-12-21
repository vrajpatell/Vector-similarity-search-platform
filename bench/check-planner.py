"""Gate the adaptive planner independently of the historical v0.2 report."""
import itertools
import json
import sys

with open(sys.argv[1], encoding="utf-8") as source:
    report = json.load(source)

name = sys.argv[2]
for shape in ("clustered", "near_isotropic"):
    (config,) = [c for c in report["configs"] if c["name"] == name and c["data"]["shape"] == shape]
    if config["queries"] < 300 or config["k"] != 10:
        sys.exit("Expected at least 300 queries at k=10")
    for threads, kind, sel in itertools.product((1, 4), ("range", "unique_terms"), (0.5, 0.2, 0.05)):
        rows = {r["value"]: r for r in config["rows"] if r["series"] == "HNSW"
                and (r["threads"], r["filter"], r["selectivity"]) == (threads, kind, sel)}
        auto = rows["auto"]
        best = max(rows[key]["qps"] for key in ("exact", "filtered_traversal", "two_hop"))
        print(name, shape, threads, kind, sel, auto["strategy_used"], auto["recall_at_10"],
              auto["qps"], "QPS, AUTO/best forced", round(auto["qps"] / best, 3))
        if rows["exact"]["recall_at_10"] != 1 or not 0.93 <= auto["recall_at_10"] <= 1:
            sys.exit("AUTO or exact recall regression")
        if shape == "near_isotropic" and auto["recall_at_10"] != 1:
            sys.exit("Diffuse benchmark filters should have exact recall")
        if shape == "clustered" and (name, sel) in {("20000x64", 0.2), ("100000x128", 0.05)}:
            if auto["recall_at_10"] < 0.98:
                sys.exit("Short two-hop walk lost too much recall")
            if auto["strategy_used"] != "hnsw(two_hop)":
                sys.exit("Unexpected plan for tight clusters at mid selectivity")
