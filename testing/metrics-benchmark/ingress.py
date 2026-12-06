"""Run paired closed-loop k6 profiles against the isolated Compose stack."""

import argparse
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import threading
import time

from confluent_kafka import ConsumerGroupTopicPartitions, TopicPartition
from confluent_kafka.admin import AdminClient, OffsetSpec
import psutil
import pymysql
import requests

BASE = "http://127.0.0.1:28080"
TOPIC = "pulseflow.raw.events"
GROUP = "pulseflow-event-group"
PARTITIONS = [TopicPartition(TOPIC, index) for index in range(4)]
STATUSES = (
    "Innodb_row_lock_waits", "Innodb_row_lock_time", "Innodb_log_waits",
    "Innodb_buffer_pool_reads", "Innodb_buffer_pool_read_requests",
    "Innodb_data_fsyncs", "Com_commit", "Threads_running",
)
SERVICES = ("java", "mysql", "redis", "kafka")
CHINA = timezone(timedelta(hours=8))


def save(path, value):
    path.write_text(json.dumps(value, indent=2, default=str) + "\n", encoding="utf-8")


def record(path, **value):
    with path.open("a", encoding="utf-8") as stream:
        stream.write(json.dumps(value, default=str) + "\n")


def connect():
    return pymysql.connect(
        host="127.0.0.1", port=23306, user="test", password="test",
        database="pulseflow_test", autocommit=True, connect_timeout=4, read_timeout=25,
    )


def query(db, sql, params=None):
    with db.cursor() as cursor:
        cursor.execute(sql, params)
        return cursor.fetchall()


def offsets(admin):
    request = ConsumerGroupTopicPartitions(GROUP, PARTITIONS)
    committed = admin.list_consumer_group_offsets([request], request_timeout=5)[GROUP].result(6)
    for part in committed.topic_partitions:
        if part.error:
            raise RuntimeError(part.error)
    seen = {part.partition: max(0, part.offset) for part in committed.topic_partitions}
    futures = admin.list_offsets({part: OffsetSpec.latest() for part in PARTITIONS}, request_timeout=5)
    ends = [futures[part].result(6).offset for part in PARTITIONS]
    positions = [seen[part.partition] for part in PARTITIONS]
    return {"at": time.time(), "committed": positions, "end": ends,
            "lag": sum(e - p for e, p in zip(ends, positions))}


def status(db):
    values = ", ".join("'" + name + "'" for name in STATUSES)
    return {key: int(value) for key, value in query(
        db, f"SHOW GLOBAL STATUS WHERE Variable_name IN ({values})"
    )}


def listener(http, result):
    response = http.get(f"{BASE}/actuator/metrics/spring.kafka.listener",
                        params={"tag": f"result:{result}"}, timeout=5)
    if result == "failure" and response.status_code == 404:
        return 0
    response.raise_for_status()
    return next(item["value"] for item in response.json()["measurements"] if item["statistic"] == "COUNT")


def lock_samples(db):
    return query(db, """SELECT r.OBJECT_NAME, r.INDEX_NAME, r.LOCK_TYPE, r.LOCK_MODE, COUNT(*)
        FROM performance_schema.data_lock_waits w
        JOIN performance_schema.data_locks r ON r.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
        GROUP BY r.OBJECT_NAME, r.INDEX_NAME, r.LOCK_TYPE, r.LOCK_MODE""")


def snapshot(directory, phase, admin, db, user_range):
    kafka = offsets(admin)
    start = time.time()
    count = query(db, "SELECT COUNT(*) FROM user_event WHERE user_id BETWEEN %s AND %s", user_range)[0][0]
    result = {"phase": phase, "kafka": kafka, "mysql_at": time.time(),
              "mysql_query_ms": 1000 * (time.time() - start), "mysql_rows": count,
              "mysql_status": status(db), "locks": lock_samples(db)}
    record(directory / "samples.jsonl", **result)
    return result


def resources(project, out, stop, abort, services=SERVICES):
    names = [f"{project}-{service}-1" for service in services]
    low_memory = 0
    while not stop.is_set():
        memory = psutil.virtual_memory()
        free = shutil.disk_usage(out).free
        item = {"at": time.time(), "host_available_bytes": memory.available,
                "host_cpu_pct": psutil.cpu_percent(), "disk_free_bytes": free}
        if memory.available < 220 * 1024**2:
            low_memory += 1
        else:
            low_memory = 0
        if low_memory >= 3 or free < 4 * 1024**3:
            abort.append("Host memory below 220 MiB for three samples or disk below 4 GiB")
        try:
            result = subprocess.run(
                ["docker", "stats", "--no-stream", "--format", "{{json .}}", *names],
                capture_output=True, text=True, timeout=8, check=True,
            )
            item["docker"] = [json.loads(line) for line in result.stdout.splitlines() if line.strip()]
        except (OSError, subprocess.SubprocessError, ValueError) as exc:
            item["docker_error"] = repr(exc)
        record(out / "resources.jsonl", **item)
        stop.wait(1)


def reconcile(db, user_range):
    raw = query(db, """SELECT user_id, DATE_FORMAT(effective_event_time, '%%Y-%%m-%%d %%H:00:00'),
                      event_type, COUNT(*), SUM(COALESCE(CAST(properties->>'$.duration' AS SIGNED),0)),
                      SUM(COALESCE(CAST(properties->>'$.price' AS DECIMAL(12,2)),0))
                      FROM user_event WHERE user_id BETWEEN %s AND %s GROUP BY 1,2,3""", user_range)
    hourly = query(db, """SELECT user_id, DATE_FORMAT(metric_hour, '%%Y-%%m-%%d %%H:00:00'),
                         event_type, event_count, duration_sum, amount_sum
                         FROM user_metric_hourly WHERE user_id BETWEEN %s AND %s""", user_range)
    expected = {item[:3]: item[3:] for item in raw}
    actual = {item[:3]: item[3:] for item in hourly}
    mismatches = [key for key in sorted(expected.keys() | actual.keys()) if expected.get(key) != actual.get(key)]
    by_type = {}
    for _, _, name, count, duration, amount in raw:
        bucket = by_type.setdefault(name, [0, 0, 0])
        bucket[0] += count
        bucket[1] += duration
        bucket[2] += amount
    totals = query(db, """SELECT COUNT(*), COUNT(DISTINCT event_id),
        COALESCE(SUM(clock_skew),0), COALESCE(SUM(marketing_trusted),0)
        FROM user_event WHERE user_id BETWEEN %s AND %s""", user_range)[0]
    digest = hashlib.sha256()
    for event_id, user_id, event_type, target_id, props in query(db, """SELECT event_id,user_id,event_type,
            target_id,properties FROM user_event WHERE user_id BETWEEN %s AND %s ORDER BY event_id""", user_range):
        normalized = (event_id, user_id, event_type, target_id, json.loads(props))
        digest.update((json.dumps(normalized, sort_keys=True) + "\n").encode("utf-8"))
    tasks = query(db, """SELECT COUNT(*), COUNT(DISTINCT target_event_id) FROM attribution_task
                        WHERE user_id BETWEEN %s AND %s""", user_range)[0]
    counts = {}
    for table in ("delivery_task", "attribution_record", "data_compensation_task"):
        counts[table] = query(db, f"SELECT COUNT(*) FROM {table}")[0][0]
    return {
        "events": totals[0], "distinct_event_ids": totals[1], "clock_skew_events": totals[2],
        "trusted_events": totals[3], "event_payload_sha256_excluding_time": digest.hexdigest(),
        "event_count_duration_amount_by_type": by_type, "raw_buckets": len(expected),
        "hourly_buckets": len(actual), "mismatched_buckets": len(mismatches),
        "mismatch_examples": [{"key": key, "raw": expected.get(key), "hourly": actual.get(key)}
                              for key in mismatches[:20]],
        "attribution_tasks": tasks[0], "distinct_attribution_targets": tasks[1],
        "bookkeeping_counts": counts,
    }


def stage(args, admin, db, http, vus, repeat):
    stem = "warmup" if repeat == 0 else f"{vus:03d}vu-r{repeat}"
    directory = args.out / stem
    directory.mkdir()
    seed = 612060 + 10 * vus + repeat
    user_base = 8_000_000 + 8192 * (vus * 4 + repeat)
    user_range = (user_base, user_base + 8191)
    env = {key: value for key, value in os.environ.items() if not key.upper().startswith("K6_")}
    env["NO_PROXY"] = "*"
    script = Path(__file__).with_name("plateau.js")
    command = ["k6", "run", "--no-usage-report", "--quiet", "--summary-trend-stats",
               "avg,med,p(95),p(99),max", "--summary-export", str(directory / "k6-summary.json"),
               "-e", f"VUS={vus}", "-e", f"ITERATIONS={args.iterations}", "-e", f"RUN_ID={stem}",
               "-e", f"SEED={seed}", "-e", f"USER_BASE={user_base}", str(script)]
    save(directory / "command.json", {"command": command, "seed": seed, "user_range": user_range})
    before_listener = {result: listener(http, result) for result in ("success", "failure")} if repeat else None
    before = snapshot(directory, "before", admin, db, user_range)
    if before["kafka"]["lag"] or before["mysql_rows"]:
        raise RuntimeError(f"{stem} requires drained Kafka and unused event/users namespace")

    stop = threading.Event()
    abort = []
    observer = threading.Thread(target=resources, args=(args.project, directory, stop, abort), daemon=True)
    observer.start()
    print(f"{stem} start, {args.iterations} iterations per VU", flush=True)
    try:
        with (directory / "k6.log").open("wb") as log:
            start = time.time()
            with subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT, env=env) as proc:
                next_sample = 0
                peak_lag = 0
                while proc.poll() is None:
                    if abort:
                        proc.terminate()
                        break
                    if time.monotonic() >= next_sample:
                        item = snapshot(directory, "load", admin, db, user_range)
                        peak_lag = max(peak_lag, item["kafka"]["lag"])
                        next_sample = time.monotonic() + 1
                    time.sleep(0.08)
                exit_code = proc.wait(timeout=15)
            stop_at = time.time()

        end = snapshot(directory, "stop", admin, db, user_range)
        final = end
        peak_lag = max(peak_lag, end["kafka"]["lag"])
        while final["kafka"]["lag"] and time.time() - stop_at < args.drain_limit:
            time.sleep(1.5)
            final = snapshot(directory, "drain", admin, db, user_range)
            peak_lag = max(peak_lag, final["kafka"]["lag"])
    finally:
        stop.set()
        observer.join(timeout=10)

    k6_path = directory / "k6-summary.json"
    k6 = json.loads(k6_path.read_text(encoding="utf-8"))["metrics"] if k6_path.exists() else {}
    accepted = k6.get("pulseflow_accepted", {}).get("count", 0)
    requests_made = k6.get("http_reqs", {}).get("count", 0)
    produced = sum(final["kafka"]["end"]) - sum(before["kafka"]["end"])
    committed = sum(final["kafka"]["committed"]) - sum(before["kafka"]["committed"])
    entered_during_load = sum(end["kafka"]["committed"]) - sum(before["kafka"]["committed"])
    audit = reconcile(db, user_range)
    paid = audit["event_count_duration_amount_by_type"].get("ORDER_PAID", [0])[0]
    listeners = {result: listener(http, result) for result in ("success", "failure")}
    listener_delta = {key: value - (before_listener or {}).get(key, 0) for key, value in listeners.items()}
    latency = k6.get("http_req_duration", {})
    elapsed = end["mysql_at"] - start
    expected_count = args.iterations * vus
    passed = (
        exit_code == 0 and not abort and not final["kafka"]["lag"]
        and expected_count == requests_made == accepted == produced == committed
        == audit["events"] == audit["distinct_event_ids"] == listener_delta["success"]
        and not listener_delta["failure"] and not audit["mismatched_buckets"]
        and not audit["clock_skew_events"] and not audit["trusted_events"]
        and paid == audit["attribution_tasks"] == audit["distinct_attribution_targets"]
        and not any(audit["bookkeeping_counts"].values())
    )
    result = {
        "stage": stem, "vus": vus, "repeat": repeat, "iterations_per_vu": args.iterations,
        "status": "PASS" if passed else "FAIL", "start_epoch": start, "stop_epoch": stop_at,
        "k6_exit": exit_code, "abort": abort, "requests": requests_made, "accepted": accepted,
        "http_qps": k6.get("http_reqs", {}).get("rate"), "http_avg_ms": latency.get("avg"),
        "http_p50_ms": latency.get("med"), "http_p95_ms": latency.get("p(95)"),
        "http_p99_ms": latency.get("p(99)"),
        "http_error_rate": k6.get("http_req_failed", {}).get("value"),
        "api_error_rate": k6.get("pulseflow_api_failures", {}).get("value"),
        "kafka_tps_during_load": entered_during_load / (end["kafka"]["at"] - start),
        "mysql_tps_during_load": end["mysql_rows"] / elapsed,
        "mysql_tps_including_drain": audit["events"] / (final["mysql_at"] - start),
        "kafka_tps_including_drain": committed / (final["kafka"]["at"] - start),
        "kafka_produced": produced, "kafka_committed": committed, "kafka_at_stop": end["kafka"],
        "kafka_final": final["kafka"], "kafka_peak_sampled_lag": peak_lag,
        "drain_observed_s": max(0, final["kafka"]["at"] - stop_at) if end["kafka"]["lag"] else 0,
        "mysql_at_stop": end["mysql_rows"], "mysql_sample_window_s": elapsed,
        "mysql_status_delta_to_drain": {key: final["mysql_status"][key] - before["mysql_status"][key]
                                        for key in STATUSES if key != "Threads_running"},
        "listener_delta": listener_delta, "reconciliation": audit,
    }
    save(directory / "stage.json", result)
    qps = result["http_qps"]
    print(f"{stem} {result['status']}: accepted={accepted} committed={committed} "
          f"mysql={audit['events']} lag_at_stop={end['kafka']['lag']} "
          f"drain_s={result['drain_observed_s']:.1f} HTTP_QPS={qps}", flush=True)
    return result


def duplicate_and_invalid(db, admin, http, out):
    now = datetime.now(CHINA).replace(tzinfo=None, microsecond=0).isoformat()
    user = 7000000
    fact = {"eventId": "pf-benchmark-duplicate", "userId": user, "eventType": "ORDER_PAID",
            "targetId": 1234, "eventTime": now, "properties": {"orderId": "exact-once", "price": 19.25}}
    before = offsets(admin)
    start = time.monotonic()
    responses = []
    bodies = (fact, fact | {"userId": user + 1, "properties": {"orderId": "other", "price": 190}},
              fact | {"eventId": "", "userId": 0})
    for index, body in enumerate(bodies):
        response = http.post(f"{BASE}/api/events", json=body, timeout=15)
        responses.append([response.status_code, response.json()])
        if index == 0:
            while not query(db, "SELECT 1 FROM user_event WHERE event_id=%s", (fact["eventId"],)):
                if time.monotonic() - start > 15:
                    break
                time.sleep(0.1)
    final = offsets(admin)
    while (final["lag"] or sum(final["committed"]) < sum(before["committed"]) + 2
           ) and time.monotonic() - start < 25:
        time.sleep(0.2)
        final = offsets(admin)
    audit = reconcile(db, (user, user + 1))
    produced = sum(final["end"]) - sum(before["end"])
    consumed = sum(final["committed"]) - sum(before["committed"])
    canonical = query(db, "SELECT user_id,properties->>'$.price' FROM user_event WHERE event_id=%s",
                      (fact["eventId"],))
    valid_responses = all(status_code == 200 and body["code"] == 200 and body["data"]["accepted"]
                          for status_code, body in responses[:2])
    invalid_rejected = responses[-1][0] >= 400 or responses[-1][1]["code"] != 200
    passed = (
        valid_responses and invalid_rejected and produced == consumed == 2 and not final["lag"]
        and canonical == ((user, "19.25"),) and audit["events"] == audit["attribution_tasks"] == 1
        and audit["mismatched_buckets"] == 0 and not any(audit["bookkeeping_counts"].values())
    )
    save(out / "duplicate-invalid.json", {"status": "PASS" if passed else "FAIL", "requests": 3,
         "responses": responses, "produced": produced, "committed": consumed,
         "canonical": canonical, "reconciliation": audit, "observed_s": time.monotonic() - start})
    return passed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--iterations", type=int, default=160)
    parser.add_argument("--vus", type=int, nargs="+", choices=(20, 50, 100, 200), default=[20, 50, 100])
    parser.add_argument("--drain-limit", type=int, default=240)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=False)
    save(args.out / "parameters.json", vars(args))
    admin = AdminClient({"bootstrap.servers": "127.0.0.1:29092"})
    with connect() as db, requests.Session() as http:
        http.trust_env = False
        processes = query(db, "SELECT COUNT(*), COALESCE(SUM(status='RUNNING'),0) FROM campaign")
        if processes != ((0, 0),):
            raise RuntimeError("Expected empty campaigns in the isolated schema")
        results = [stage(args, admin, db, http, 5, 0)]
        for vus in args.vus:
            if results[-1]["abort"] or results[-1]["kafka_final"]["lag"]:
                break
            for repeat in range(1, 4):
                results.append(stage(args, admin, db, http, vus, repeat))
                if results[-1]["abort"] or results[-1]["kafka_final"]["lag"]:
                    break
        save(args.out / "stages.json", results)
        probe = duplicate_and_invalid(db, admin, http, args.out) if not results[-1]["kafka_final"]["lag"] else False
        return 0 if all(result["status"] == "PASS" for result in results) and probe else 2


if __name__ == "__main__":
    raise SystemExit(main())
