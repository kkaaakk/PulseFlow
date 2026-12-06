"""Recompute tables from the saved JSON/JSONL, without running more tests."""

import argparse
from collections import Counter, defaultdict
import csv
import json
import math
from pathlib import Path
import re
from statistics import mean, median


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def lines(path):
    if path.exists():
        with path.open(encoding="utf-8-sig") as stream:
            return [json.loads(line) for line in stream if line.strip()]
    return []


def percent_drop(before, after):
    return 100 * (1 - after / before) if before else None


def ranges(values):
    return {"min": min(values), "median": median(values), "max": max(values)} if values else None


def latencies(numbers):
    values = sorted(numbers)
    return {"n": len(values), "avg_ms": mean(values), "p50_ms": median(values),
            "p95_ms": values[math.ceil(0.95 * len(values)) - 1],
            "p99_ms": values[math.ceil(0.99 * len(values)) - 1]}


def sql_totals(event):
    fields = ("sql_ms", "calls", "rows_examined", "rows_sent", "statement_cpu_ms")
    return {field: sum(row.get(field, 0) for row in event["statements"]) for field in fields}


def units(s):
    value, prefix = re.fullmatch(r"\s*([0-9.]+)\s*([kKMGT]?i?B)\s*", s).groups()
    mul = {"B": 1, "kB": 1000, "KB": 1000, "MB": 1000**2, "GB": 1000**3, "TB": 1000**4,
           "KiB": 1024, "MiB": 1024**2, "GiB": 1024**3, "TiB": 1024**4}
    return float(value) * mul[prefix] / 1024**2


def resource_stats(iterable):
    groups = defaultdict(lambda: {"cpu": [], "mem": []})
    for sample in iterable:
        for container in sample.get("docker", []):
            match = re.search(r"-(mysql|redis|kafka|java)-1$", container["Name"])
            if match:
                groups[match[1]]["cpu"].append(float(container["CPUPerc"].removesuffix("%")))
                groups[match[1]]["mem"].append(units(container["MemUsage"].split("/")[0]))
    return {service: {"n": len(metrics["cpu"]), "cpu_pct": ranges(metrics["cpu"]),
                      "memory_mib": ranges(metrics["mem"])} for service, metrics in groups.items()}


def ingress(path):
    if (path / "runs").is_dir():
        path = path / "runs"
    runs = [read(p) for p in sorted(path.glob("*/stage.json"))]
    by_vus = defaultdict(list)
    for run in runs:
        directory = path / run["stage"]
        samples = lines(directory / "samples.jsonl")
        res = lines(directory / "resources.jsonl")
        run["http_duration_s"] = run["requests"] / run["http_qps"] if run["http_qps"] else None
        run["resources_during_load_and_drain"] = resource_stats(res)
        run["host_low_available_mib"] = min((s["host_available_bytes"] / 2**20 for s in res), default=None)
        run["lock_observations"] = dict(Counter(
            "/".join(str(v) for v in row[:4]) for sample in samples for row in sample.get("locks", [])))
        if run["repeat"]:
            by_vus[run["vus"]].append(run)
    metrics = ("http_qps", "http_p95_ms", "http_p99_ms", "http_error_rate", "api_error_rate", "http_duration_s",
               "kafka_tps_during_load", "mysql_tps_during_load", "mysql_tps_including_drain",
               "kafka_tps_including_drain", "kafka_peak_sampled_lag", "drain_observed_s")
    grouped = {str(vus): {metric: ranges([run[metric] for run in group if run[metric] is not None])
                          for metric in metrics} for vus, group in by_vus.items()}
    probe = path / "duplicate-invalid.json"
    return {
        "runs": runs, "summary": grouped,
        "load_events_reconciled": sum(run["reconciliation"]["events"] for run in runs
                                      if run["repeat"] and run["status"] == "PASS"),
        "probe": read(probe) if probe.exists() else None,
    }


def summarize(args):
    new, old = ingress(args.new), ingress(args.old)
    paired = []
    old_runs = {run["stage"]: run for run in old["runs"]}
    for run in new["runs"]:
        other = old_runs.get(run["stage"])
        if other:
            paired.append({"run": run["stage"], "same_payload_without_timestamp":
                run["reconciliation"]["event_payload_sha256_excluding_time"]
                == other["reconciliation"]["event_payload_sha256_excluding_time"]})
    resources = lines(args.metrics / "resources.jsonl")
    aggregation = {}
    for size in (1000, 10000, 50000):
        group = lines(args.metrics / f"aggregate-{size}.jsonl")
        manifest = args.metrics / f"fixture-{size}.json"
        phases = [row | sql_totals(row) | {"resources": resource_stats(sample for sample in resources
                 if row["start_ms"] <= sample["at"] * 1000 <= row["end_ms"])}
                  for row in group if row["event"] == "sql_phase"]
        per_group = {}
        for key in ("A_raw", "B_buckets", "daily_job", "window_job"):
            samples = [p for p in phases if key in (p["phase"], p["group"])]
            if samples:
                per_group[key] = {col: ranges([p[col] for p in samples])
                                  for col in ("wall_ms", "sql_ms", "calls", "rows_examined", "statement_cpu_ms",
                                              "mysql_instrumented_bytes_after")}
                for term, status in (("buffer_pool_logical_reads", "Innodb_buffer_pool_read_requests"),
                                     ("buffer_pool_physical_reads", "Innodb_buffer_pool_reads"),
                                     ("disk_tmp_tables", "Created_tmp_disk_tables")):
                    per_group[key][term] = ranges([p["mysql_status_delta"][status] for p in samples])
        deltas = {}
        if set(("A_raw", "B_buckets")) <= per_group.keys():
            for key in ("wall_ms", "sql_ms", "rows_examined", "statement_cpu_ms",
                        "buffer_pool_logical_reads", "buffer_pool_physical_reads"):
                deltas[key] = percent_drop(per_group["A_raw"][key]["median"], per_group["B_buckets"][key]["median"])
        aggregation[str(size)] = {"results": per_group, "reductions_pct": deltas, "phases": phases,
            "value_comparisons": [row for row in group if row["event"] == "aggregate_compare"],
            "window_jobs": [row for row in group if row["event"] == "window_verify"],
            "fixture": read(manifest) if manifest.exists() else None}

    cache = lines(args.metrics / "cache.jsonl")
    reliability = lines(args.reliability / "reliability.jsonl")
    probes = [row for row in reliability if row["event"] == "reliability"]
    sample_groups = defaultdict(list)
    for row in cache + reliability:
        if row["event"] == "query_sample" and row["scenario"] != "warmup":
            sample_groups[(row["scenario"], row["size"], row["group"])].append(row)
    lookup = []
    for (scenario, size, group), values in sorted(sample_groups.items()):
        phases = [sql_totals(row) for row in cache + reliability if row["event"] == "sql_phase"
                  and row["size"] == size and (row["group"] == f"{group}_{scenario}"
                  or (scenario == "redis_down" and row["phase"] == "cache_outage"))]
        hits = [row["actual_cache_hits"] for row in values if row["actual_cache_hits"] is not None]
        lookup.append({"scenario": scenario, "size": size, "group": group,
            **latencies([row["lookup_ms"] for row in values]),
            "mysql_queries_per_sample": mean(row["mysql_queries"] for row in values),
            "mysql_rows_examined_per_sample": sum(p["rows_examined"] for p in phases) / len(values) if phases else None,
            "cache_hits": sum(hits) if hits else None, "actual_cache_ratio": sum(hits) / (size*len(hits)) if hits else None,
            "mismatches": sum(not row["same"] for row in values)})
    full = {}
    for group, scenario in (("B", "repeated"), ("D", "repeated"), ("D", "half"), ("D", "cold")):
        label = f"{group}_{scenario}"
        phases = [row for row in cache if row["event"] == "sql_phase"
                  and row["phase"] == "full_audience" and row["group"] == label]
        samples = [row for row in cache if row["event"] == "audience_sample"
                   and row["group"] == group and row["scenario"] == scenario]
        if phases and samples:
            hits = [row["actual_cache_hits"] for row in samples if row["actual_cache_hits"] is not None]
            full[label] = {"elapsed": latencies([row["wall_ms"] for row in phases]),
                           "window_lookup": latencies([row["lookup_ms"] for row in samples]),
                           "mysql_window_queries": ranges([row["mysql_queries"] for row in samples]),
                           "mysql_all_rows_examined": ranges([sql_totals(row)["rows_examined"] for row in phases]),
                           "mysql_all_queries": ranges([sql_totals(row)["calls"] for row in phases]),
                           "candidates": samples[0]["candidates"], "matched": samples[0]["matched"],
                           "actual_cache_ratio": sum(hits)/sum(row["candidates"] for row in samples) if hits else None,
                           "mismatches": sum(not row["same"] for row in samples)}
    data = {"ingress_76a0487": new, "ingress_b82cc17": old, "payload_pairs": paired,
            "aggregation": aggregation, "lookup": lookup, "audience": full,
            "cache_refresh": [row for row in cache if row["event"] in ("concurrent_refresh", "redis_memory")],
            "reliability": sorted(probes, key=lambda p: p["id"]),
            "metric_scope": read(args.metrics / "scope.json") if (args.metrics / "scope.json").exists() else None}
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "results.json").write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n",
                                          encoding="utf-8", newline="\n")
    with (args.out / "ingress-per-run.csv").open("w", encoding="utf-8", newline="") as stream:
        columns = ["revision", "stage", "vus", "repeat", "status", "requests", "accepted", "http_duration_s",
                   "http_qps", "http_p50_ms", "http_p95_ms", "http_p99_ms", "http_error_rate", "api_error_rate",
                   "kafka_tps_during_load", "mysql_tps_during_load", "kafka_tps_including_drain",
                   "mysql_tps_including_drain", "end_lag", "kafka_peak_sampled_lag", "drain_observed_s", "kafka_committed",
                   "row_lock_waits", "row_lock_wait_ms", "mysql_cpu_peak_pct", "mysql_peak_mib", "mismatched_hourly_buckets"]
        writer = csv.DictWriter(stream, fieldnames=columns, extrasaction="ignore", lineterminator="\n")
        writer.writeheader()
        for state, revision in [(new, "76a0487"), (old, "b82cc17")]:
            for run in state["runs"]:
                mysql = run["resources_during_load_and_drain"].get("mysql", {})
                writer.writerow(run | {"revision": revision, "end_lag": run["kafka_at_stop"]["lag"],
                    "row_lock_waits": run["mysql_status_delta_to_drain"]["Innodb_row_lock_waits"],
                    "row_lock_wait_ms": run["mysql_status_delta_to_drain"]["Innodb_row_lock_time"],
                    "mysql_cpu_peak_pct": mysql.get("cpu_pct", {}).get("max"),
                    "mysql_peak_mib": mysql.get("memory_mib", {}).get("max"),
                    "mismatched_hourly_buckets": run["reconciliation"]["mismatched_buckets"]})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for path in ("new", "old", "metrics", "reliability", "out"):
        parser.add_argument("--" + path, required=True, type=Path)
    summarize(parser.parse_args())
