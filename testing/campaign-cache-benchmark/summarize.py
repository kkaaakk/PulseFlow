"""Summarize completed Phase 02.4 rounds and retain the per-round evidence."""

import argparse
from collections import defaultdict
import csv
import hashlib
import json
from pathlib import Path
from statistics import median
import zipfile


MODES = ("ORIGINAL", "MYSQL_JOIN", "REDIS", "CAFFEINE", "MULTI_LEVEL")
PAIRS = tuple(zip(MODES, MODES[1:])) + (("MYSQL_JOIN", "CAFFEINE"),)
HIKARI = "hikaricp.connections."


def read(path):
    with path.open(encoding="utf-8") as stream:
        return [json.loads(line) for line in stream]


def environment(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    background = data.pop("background_docker_before")
    data["background_docker_cpu_and_memory_before"] = [line.split(maxsplit=1)[1] for line in background.splitlines()]
    return data


def flatten(phase, row, source):
    result = {key: row[key] for key in ("scenario", "mode", "repeat", "ok")}
    result["source"] = source.name + "/" + row.get("files", "rounds.jsonl")
    for k in ("ttl", "candidates", "mixed", "threads", "requests", "success", "failures", "tps", "elapsed_s",
              "p50_ms", "p95_ms", "p99_ms", "mean_ms", "sql_per_op", "kafka_tps", "listener_window_s", "peak_raw_lag",
              "peak_delivery_lag", "raw_kafka_drain_ms", "delivery_kafka_drain_ms", "business_drain_ms",
              "business_success_rate", "startup_ms", "first_read_ms", "redis_ttl_before_start_ms",
              "redis_ttl_before_first_read_ms", "redis_ttl_before_update_ms", "redis_ttl_before_reload_ms", "recovery_ms"):
        if k in row:
            result[k] = row[k]
    result.update(row["cache"])
    result["redis_total_commands"] = row.get("redis_commands", {}).get("total_commands_processed")
    meters = row.get("meters", {})
    result["hikari_acquisitions"] = meters.get(HIKARI + "acquire.count")
    result["hikari_acquire_total_s"] = meters.get(HIKARI + "acquire.total")
    result["hikari_timeouts"] = meters.get(HIKARI + "timeout.count")
    if phase == "jmeter":
        result.update(http_qps=row["http"]["http_qps"], http_error_rate=row["http"]["error_rate"],
                      http_p95_ms=row["http"]["latency_ms"]["p95"], decision_p50_ms=row["decision"]["p50"],
                      decision_p95_ms=row["decision"]["p95"], decision_p99_ms=row["decision"]["p99"],
                      fingerprint=row["fixture"], **row["validation"])
    if phase == "multi":
        result["pubsub_observed"] = bool(row["notification"]) if "notification" in row else None
        if "rewarm" in row:
            result["rewarm_p95_ms"] = row["rewarm"]["p95_ms"]
            result["rewarm_sql"] = row["rewarm"]["cache"]["sql"]
    resource = row.get("resources", {})
    if resource and "gc_count" not in resource:
        states = list(resource.values())
        resource = {key: sum(s[key] for s in states) if key.startswith("gc_") else max(s[key] for s in states)
                    for key in states[0]}
    result.update(resource)
    return result


def grouped(rows, phase):
    keys = {"java": ("ttl", "scenario", "candidates", "mixed", "threads", "mode"),
            "jmeter": ("scenario", "threads", "mode"), "multi": ("ttl", "scenario", "mode")}[phase]
    groups = defaultdict(list)
    for row in rows:
        groups[tuple(row[k] for k in keys)].append(row)
    result = []
    for group, runs in groups.items():
        dimensions = dict(zip(keys, group))
        complete = [row for row in runs if row["ok"]]
        measurements = {}
        for key in dict.fromkeys(key for row in complete for key in row):
            if key in (*keys, "repeat", "ok"):
                continue
            values = [row[key] for row in complete if type(row.get(key)) in (int, float)]
            if values:
                measurements[key] = {"median": median(values), "min": min(values), "max": max(values)}
        result.append({**dimensions, "n": len(complete), "failed": len(runs) - len(complete), "measurements": measurements})
    return result


def comparisons(groups):
    defs = {
        "java": (("sql_per_op", "p95_ms"), ("tps",)),
        "jmeter": (("sql", "decision_p95_ms", "raw_kafka_drain_ms", "business_drain_ms"), ("kafka_tps",)),
        "multi": (("sql", "p95_ms", "redis_reads", "recovery_ms"), ("tps",)),
    }
    for phase, (reduce, improve) in defs.items():
        by_scope = defaultdict(dict)
        for row in groups[phase]:
            if phase == "jmeter" and row["scenario"] != "formal":
                continue
            scope = tuple((k, v) for k, v in row.items() if k not in ("mode", "n", "failed", "measurements"))
            by_scope[scope][row["mode"]] = row
        for scope, by_mode in by_scope.items():
            for baseline, candidate in PAIRS:
                if baseline not in by_mode or candidate not in by_mode:
                    continue
                base, challenger = by_mode[baseline], by_mode[candidate]
                for metric in (*reduce, *improve):
                    if metric not in base["measurements"] or metric not in challenger["measurements"]:
                        continue
                    a = base["measurements"][metric]["median"]
                    b = challenger["measurements"][metric]["median"]
                    sign = -1 if metric in reduce else 1
                    yield {"phase": phase, **dict(scope), "baseline": baseline, "candidate": candidate,
                           "baseline_n": base["n"], "candidate_n": challenger["n"], "metric": metric,
                           "baseline_median": a, "candidate_median": b,
                           "better_percent": sign * 100 * (b - a) / a if a > 0 else None}


def write_csv(path, rows):
    rows = list(rows)
    columns = list(dict.fromkeys(key for row in rows for key in row))
    with path.open("w", encoding="utf-8-sig", newline="") as stream:
        output = csv.DictWriter(stream, fieldnames=columns, lineterminator="\n")
        output.writeheader()
        for row in rows:
            output.writerow({key: json.dumps(val, ensure_ascii=False, separators=(",", ":")) if isinstance(val, dict) else val
                             for key, val in row.items()})


def fmt(value, rate=False):
    if rate:
        precision = 5 if 0.9999 < value < 1 else 2
        return f"{value:.{precision}%}"
    return f"{value:,.4f}".rstrip("0").rstrip(".") if value else "0"


def cell(row, key):
    metric = row["measurements"].get(key)
    if not metric:
        return "—"
    rate = key.endswith("_rate")
    mid, low, high = [fmt(metric[k], rate) for k in ("median", "min", "max")]
    return mid if low == high else f"{mid} [{low}–{high}]"


def table(lines, heading, rows, dimensions, values):
    columns = list(dimensions.values()) + ["轮数"] + list(values.values())
    lines.extend([f"### {heading}", "", "| " + " | ".join(columns) + " |",
                  "| " + " | ".join(["---"] * len(columns)) + " |"])
    for row in rows:
        fields = [str(row[key]) if key != "mixed" else ("混合窗口" if row[key] else "全有效") for key in dimensions]
        fields.append(str(row["n"]))
        fields.extend(cell(row, k) for k in values)
        lines.append("| " + " | ".join(fields) + " |")
    lines.append("")


def tables(destination, groups):
    lines = ["# Phase 02.4 性能分组结果", "", "每格为各轮中位数。方括号为最小值–最大值。相同则只显示中位数。",
             "`—` 表示该场景不适用此指标。并发冷读的 TPS 仅表示首读批次的完成率。", ""]
    config = {"p50_ms": "P50 ms", "p95_ms": "P95 ms", "p99_ms": "P99 ms", "tps": "读取 TPS", "sql_per_op": "SQL/op",
              "caffeine_hit_rate": "L1 命中率", "redis_hit_rate": "Redis 命中率"}
    rows = groups["java"]
    sort = lambda r: (r["candidates"], r["mixed"], r["threads"], MODES.index(r["mode"]))
    for scenario, profile, title in (("hot", "hot", "Java 理想热态"), ("cold", "hot", "Java 首次冷读"),
                                     ("periodic", "equal", "Java 周期性过期 · 统一 TTL"),
                                     ("periodic", "candidate", "Java 周期性过期 · 候选 TTL")):
        matching = sorted((r for r in rows if r["scenario"] == scenario and r["ttl"] == profile), key=sort)
        table(lines, title, matching, {"candidates": "候选", "mixed": "窗口", "threads": "线程", "mode": "模式"}, config)
    formal = sorted((r for r in groups["jmeter"] if r["scenario"] == "formal"),
                    key=lambda r: (r["threads"], MODES.index(r["mode"])))
    table(lines, "JMeter 正式轮次", formal,
          {"threads": "线程", "mode": "模式"}, {"http_qps": "HTTP QPS", "http_p95_ms": "HTTP P95 ms",
           "decision_p95_ms": "决策 P95 ms", "kafka_tps": "Kafka TPS", "raw_kafka_drain_ms": "原始 Kafka 排空 ms",
           "business_drain_ms": "完整排空 ms", "peak_raw_lag": "采样峰值 Lag", "sql": "配置 SQL", "http_error_rate": "HTTP 错误率"})
    table(lines, "JMeter 决策分位与业务验收", formal, {"threads": "线程", "mode": "模式"},
          {"decision_p50_ms": "决策 P50 ms", "decision_p99_ms": "决策 P99 ms",
           "delivery_kafka_drain_ms": "触达 Kafka 排空 ms", "business_success_rate": "业务成功率",
           "redis_reads": "Redis 配置读", "redis_total_commands": "Redis 总命令", "hikari_active_peak_observed": "活跃连接峰值",
           "hikari_pending_peak_observed": "等待连接线程峰值", "hikari_timeouts": "连接超时"})
    for scenario, title in (("steady", "双实例稳定读取"), ("simultaneous-cold", "双实例同时冷读"),
                            ("process-restart", "单实例进程重启"), ("writer-invalidation", "配置提交与失效")):
        matching = sorted((r for r in groups["multi"] if r["scenario"] == scenario),
                          key=lambda r: (r["ttl"] != "equal", MODES.index(r["mode"])))
        table(lines, title, matching, {"ttl": "TTL", "mode": "模式"},
              {"tps": "读取 TPS", "p95_ms": "P95 ms", "sql": "MySQL 配置查询", "redis_reads": "Redis 配置读",
               "caffeine_hit_rate": "L1 命中率", "redis_hit_rate": "Redis 命中率", "startup_ms": "启动 ms",
               "recovery_ms": "失效后恢复 ms"})
    (destination / "tables.md").write_text("\n".join(lines), encoding="utf-8", newline="\n")


def representative(destination, sources, raw_rows):
    with zipfile.ZipFile(destination / "representative.zip", "w", zipfile.ZIP_DEFLATED, compresslevel=8) as archive:
        for phase, pairs in raw_rows.items():
            picked = []
            for source, row in pairs:
                if row["repeat"] != 1:
                    continue
                if phase == "java" and row["candidates"] == 10 and not row["mixed"] and row["threads"] == 16:
                    picked.append(row)
                elif phase == "multi":
                    picked.append(row)
                elif phase == "jmeter" and row["scenario"] == "formal" and row["threads"] == 100:
                    folder = source / row["files"]
                    for name in ("events.csv", "result.jtl", "result.json", "samples.jsonl", "broker-records.jsonl"):
                        archive.write(folder / name, f"{phase}/{folder.name}/{name}")
            if picked:
                archive.writestr(f"{phase}/rounds.jsonl", "".join(json.dumps(r, separators=(",", ":")) + "\n" for r in picked))
        for phase, paths in sources.items():
            for path in paths:
                archive.write(path / "switches.jsonl", f"{phase}/{path.name}-switches.jsonl")
                if phase in ("java", "multi"):
                    archive.write(path / "signatures.jsonl", f"{phase}/{path.name}-signatures.jsonl")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", type=Path, nargs="+", required=True)
    parser.add_argument("--jmeter", type=Path, nargs="+", required=True)
    parser.add_argument("--multi", type=Path, nargs="+", required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    sources = {phase: getattr(args, phase) for phase in ("java", "jmeter", "multi")}
    environments, groups, raw_rows = {}, {}, {}
    for phase, paths in sources.items():
        environments[phase] = {p.name: environment(p / "environment.json") for p in paths}
        raw_rows[phase] = [(p, row) for p in paths for row in read(p / "rounds.jsonl")]
        rows = [flatten(phase, row, p) for p, row in raw_rows[phase]]
        write_csv(args.out / f"{phase}-rounds.csv", rows)
        groups[phase] = grouped(rows, phase)
    environments["jmeter_tool"] = {p.name: json.loads((p / "jmeter.json").read_text(encoding="utf-8")) for p in args.jmeter}
    for name, data in (("summary.json", groups), ("environment.json", environments)):
        (args.out / name).write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8", newline="\n")
    write_csv(args.out / "improvements.csv", comparisons(groups))
    tables(args.out, groups)
    representative(args.out, sources, raw_rows)
    manifest = []
    for phase, folders in sources.items():
        for folder in folders:
            for path in sorted(p for p in folder.rglob("*") if p.is_file()):
                manifest.append({"phase": phase, "folder": folder.name, "file": path.relative_to(folder).as_posix(),
                                 "bytes": path.stat().st_size, "sha256": hashlib.sha256(path.read_bytes()).hexdigest()})
    write_csv(args.out / "local-artifacts.csv", manifest)


if __name__ == "__main__":
    main()
