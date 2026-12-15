"""JMeter execution, Kafka timing and durable business assertions."""

from collections import Counter
import csv
from datetime import datetime, timedelta
from decimal import Decimal
import hashlib
import json
import os
import secrets
import shutil
import subprocess
import sys
import time

from confluent_kafka import Consumer, ConsumerGroupTopicPartitions, TopicPartition
from confluent_kafka.admin import AdminClient, NewTopic, OffsetSpec

from fixture import DELAY_SECONDS, FIRST_CAMPAIGN, reset_business, seed
from micro import bins_summary, cache_summary
from stack import HERE, KAFKA, PORTS, APPS, append, calls, connect_db, meters_delta, now_ms, query, redis_stats, resources, save, stats_delta

sys.path.insert(0, str(HERE.parent / "jmeter"))
from generate import CHINA, FIRST_USER, dnd, fingerprint, generate  # noqa: E402


RAW = "pulseflow.raw.events"
DELIVERY = "pulseflow.delivery"
GROUPS = {RAW: ("pulseflow-event-group", 4), DELIVERY: ("pulseflow-delivery-group", 2)}
DELAYED = "delay:pending:DELAYED_CAMPAIGN"
POLL_SECONDS = 0.25


def offsets(admin):
    parts = {topic: [TopicPartition(topic, i) for i in range(assigned)] for topic, (_, assigned) in GROUPS.items()}
    ends = admin.list_offsets({p: OffsetSpec.latest() for group in parts.values() for p in group}, request_timeout=5)
    commits = {topic: admin.list_consumer_group_offsets([ConsumerGroupTopicPartitions(group, parts[topic])],
                   request_timeout=5)[group] for topic, (group, _) in GROUPS.items()}
    result = {}
    for topic in GROUPS:
        committed = commits[topic].result(6).topic_partitions
        if any(p.error for p in committed):
            raise RuntimeError(f"Invalid Kafka consumer offsets: {committed}")
        by_partition = {p.partition: max(0, p.offset) for p in committed}
        result[topic] = {"end": [ends[p].result(6).offset for p in parts[topic]],
                         "committed": [by_partition.get(p.partition, 0) for p in parts[topic]]}
        result[topic]["lag"] = sum(max(0, e - c) for e, c in zip(result[topic]["end"], result[topic]["committed"]))
    return result


def clock_offset(redis):
    # Translate Windows polling timestamps to the broker's VM clock using the lowest Redis TIME RTT.
    trials = []
    for _ in range(5):
        a = now_ms()
        sec, us = redis.time()
        b = now_ms()
        trials.append((b - a, sec * 1000 + us / 1000 - (a + b) / 2))
    rtt, offset = min(trials)
    return {"rtt_ms": rtt, "broker_minus_host_ms": offset}


def raw_records(directory, base, end):
    consumer = Consumer({"bootstrap.servers": KAFKA, "group.id": "p24-audit-" + secrets.token_hex(5),
                         "enable.auto.commit": False, "allow.auto.create.topics": False})
    starts = base[RAW]["end"]
    stops = end[RAW]["end"]
    assigned = [TopicPartition(RAW, i, start) for i, start in enumerate(starts) if stops[i] > start]
    data = []
    try:
        if assigned:
            consumer.assign(assigned)
            deadline = time.monotonic() + 15
            while len(data) < sum(stops) - sum(starts) and time.monotonic() < deadline:
                msg = consumer.poll(0.25)
                if msg is None:
                    continue
                if msg.error():
                    raise RuntimeError(msg.error())
                if msg.offset() >= stops[msg.partition()]:
                    continue
                ttype, stamp = msg.timestamp()
                payload = json.loads(msg.value())
                data.append({"id": payload["eventId"], "trusted": payload["marketingTrusted"],
                             "user": payload["userId"], "type": payload["eventType"], "timestamp_type": ttype,
                             "append_ms": stamp, "partition": msg.partition(), "offset": msg.offset()})
    finally:
        consumer.close()
        if data:
            with (directory / "broker-records.jsonl").open("x", encoding="utf-8") as stream:
                for row in data:
                    stream.write(json.dumps(row, separators=(",", ":")) + "\n")
    return data


def task_expectations(rows):
    immediate = {row["eventId"]: row["userId"] for i, row in enumerate(rows) if i % 4 == 0 and not dnd(i)}
    delayed = sum(row["eventType"] == "ADD_CART" for row in rows)
    return immediate, delayed


def progress(db, redis):
    return {"events": query(db, "SELECT COUNT(*) FROM user_event")[0][0],
            "sent_published": query(db, "SELECT COUNT(*) FROM delivery_task WHERE dispatch_status='PUBLISHED' AND status='SENT'")[0][0],
            "receipts": query(db, "SELECT COUNT(*) FROM in_app_message")[0][0],
            "delayed": redis.zcard(DELAYED),
            "compensations": query(db, "SELECT COUNT(*) FROM data_compensation_task")[0][0]}


def validate(db, redis, rows, raw, accepted, listener, decision_n, delivered, raw_offset_count):
    by_id = {row["eventId"]: (row["userId"], row["eventType"]) for row in rows}
    broker = {row["id"]: (row["user"], row["type"]) for row in raw}
    stored = query(db, "SELECT event_id,user_id,event_type,marketing_trusted,clock_skew FROM user_event")
    actual_facts = {eid: (user, kind) for eid, user, kind, _, _ in stored}
    metrics = query(db, "SELECT user_id,metric_hour,event_type,event_count,duration_sum,amount_sum FROM user_metric_hourly")
    expected = set()
    for row in rows:
        bucket = datetime.fromisoformat(row["eventTime"]).replace(minute=0, second=0, microsecond=0)
        props = row["properties"]
        expected.add((row["userId"], bucket, row["eventType"], 1, props.get("duration", 0), Decimal(str(props.get("price", 0)))))
    immediate, delayed = task_expectations(rows)
    tasks = query(db, "SELECT id,trigger_event_id,campaign_id,user_id,status,dispatch_status,dedup_key FROM delivery_task")
    actual_tasks = {(event, user) for _, event, _, user, _, _, _ in tasks}
    expected_tasks = set(immediate.items())
    receipts = set(query(db, "SELECT business_key,user_id,campaign_id FROM in_app_message"))
    members = redis.zrange(DELAYED, 0, -1, withscores=True)
    stamp = datetime.fromisoformat(rows[0]["eventTime"]).replace(tzinfo=CHINA) + timedelta(seconds=DELAY_SECONDS)
    compensations = query(db, "SELECT COUNT(*) FROM data_compensation_task")[0][0]
    duplicate_tasks = len(tasks) - len(actual_tasks)
    checks = {
        "http_ids": Counter(accepted) == Counter(by_id.keys()),
        "broker_records": len(raw) == raw_offset_count == len(rows) and broker == by_id
                          and all(r["trusted"] and r["timestamp_type"] == 2 for r in raw),
        "durable_facts": len(stored) == len(rows) and actual_facts == by_id
                         and all(trusted == 1 and skew == 0 for _, _, _, trusted, skew in stored),
        "hourly_metrics": len(metrics) == len(expected) and set(metrics) == expected,
        "decisions": decision_n == listener["completed"] == len(rows) and listener["failures"] == compensations == 0,
        "tasks": actual_tasks == expected_tasks and duplicate_tasks == 0 and len(tasks) == delivered
                 and all(c == FIRST_CAMPAIGN and s == "SENT" and p == "PUBLISHED" and key == f"{c}:{u}:{e}"
                         for _, e, c, u, s, p, key in tasks),
        "in_app_receipts": receipts == {(tid, u, c) for tid, _, c, u, _, _, _ in tasks},
        "delayed_queue": len(members) == delayed and all(score == stamp.timestamp() * 1000 for _, score in members)
                         and redis.zcard("delay:processing:DELAYED_CAMPAIGN") == 0,
    }
    return {"checks": checks, "accepted": len(accepted), "broker_records": len(raw), "unique_events": len(stored),
            "metric_rows": len(metrics), "metric_count": sum(m[3] for m in metrics), "metric_duration_sum": sum(m[4] for m in metrics),
            "metric_amount_sum": str(sum(m[5] for m in metrics)), "decision_successes": max(0, decision_n - compensations),
            "decision_failures": compensations, "listener_failures": listener["failures"], "tasks": len(tasks),
            "duplicate_tasks": duplicate_tasks, "receipts": len(receipts), "delayed": len(members),
            "compensations": compensations, "expected_tasks": len(immediate), "expected_delayed": delayed,
            "expected_types": dict(Counter(row["eventType"] for row in rows))}


def jmeter_bin(home):
    launcher = home.resolve() / "bin/ApacheJMeter.jar"
    java = shutil.which("java")
    if not launcher.is_file() or not java:
        raise RuntimeError("JMeter binary distribution and a JDK must be available")
    return [java, "-Xms256m", "-Xmx768m", "-XX:MaxMetaspaceSize=256m", "-Djava.awt.headless=true",
            "-Dfile.encoding=UTF-8", "-jar", str(launcher)]


def read_jtl(path):
    with path.open(encoding="utf-8", newline="") as stream:
        data = list(csv.DictReader(stream))
    if not data:
        raise RuntimeError("JMeter produced no sample rows")
    start = min(int(r["timeStamp"]) for r in data)
    end = max(int(r["timeStamp"]) + int(r["elapsed"]) for r in data)
    accepted = [r["event_id"] for r in data if r["success"] == "true" and r["responseCode"] == "200"]
    duration = (end - start) / 1000
    histogram = Counter(int(r["elapsed"]) for r in data)
    return accepted, {"samples": len(data), "failures": len(data) - len(accepted), "error_rate": 1 - len(accepted) / len(data),
                      "http_qps": len(accepted) / duration, "sample_window_s": duration, "latency_ms": bins_summary(histogram.items())}


def decision_histogram(before, after, expected):
    old = dict(before["decision_buckets_ms"])
    prev = 0
    bins = []
    for upper, cumulative in after["decision_buckets_ms"]:
        current = round(cumulative - old[upper])
        bins.append((upper, current - prev))
        prev = current
    summary = bins_summary(bins)
    return {**summary, "buckets_ms": bins, "complete": prev == expected and expected > 0 and all(n >= 0 for _, n in bins)}


def round_run(stack, admin, engine, run_key, mode, threads, count, repeat, scenario):
    name = f"{scenario}-{mode.lower().replace('_', '-')}-{threads}-{repeat}"
    directory = stack.out / name
    directory.mkdir()
    args = stack.args
    base = offsets(admin)
    if any(v["lag"] for v in base.values()):
        raise RuntimeError("Consumer groups must drain before the isolated tables are reset")
    with connect_db() as db:
        reset_business(db, stack.redis, FIRST_USER, max(count, args.requests), dnd)
        stack.api("clear", method="POST")
        stack.api("reset-listener", method="POST")
        redis_before = redis_stats(stack.redis)
        before = stack.api("state", histogram="true")
        clock = clock_offset(stack.redis)
        rows = generate(directory / "events.csv", f"{run_key}-{name}", count)
        immediate, delayed = task_expectations(rows)
        props = directory / "local.properties"
        props.write_text(f"sourceToken={stack.token}\n", encoding="ascii")
        command = engine + ["-n", "-t", str(HERE.parent / "jmeter/campaign-load-test.jmx"),
                            "-l", str(directory / "result.jtl"), "-j", str(directory / "jmeter.log"),
                            "-e", "-o", str(directory / "report"), "-q", str(props),
                            f"-Jthreads={threads}", f"-Jrequests={count}", f"-Jramp={args.ramp}", f"-Jinterval={args.interval}",
                            f"-Jport={PORTS[APPS[0]]}", f"-Jevents={directory / 'events.csv'}", "-Jsample_variables=event_id",
                            "-Jjmeter.save.saveservice.timestamp_format=ms", "-Jsampleresult.timestamp.start=true"]
        save(directory / "launch.json", {"command": command, "start_offsets": base, "clock": clock})
        states = [before]
        raw_empty = delivery_empty = complete = None
        peak_raw = peak_delivery = 0
        last_progress = None
        try:
            with (directory / "jmeter-console.log").open("x", encoding="utf-8") as log, subprocess.Popen(
                    command, stdout=log, stderr=subprocess.STDOUT, cwd=args.jmeter_home, env=os.environ) as process:
                deadline = time.monotonic() + 120
                exit_without_progress = None
                while time.monotonic() < deadline:
                    at = time.monotonic()
                    current = offsets(admin)
                    tick = now_ms() + clock["broker_minus_host_ms"]
                    state = stack.api("state")
                    states.append(state)
                    raw_count = sum(current[RAW]["end"]) - sum(base[RAW]["end"])
                    delivery_count = sum(current[DELIVERY]["end"]) - sum(base[DELIVERY]["end"])
                    peak_raw = max(peak_raw, current[RAW]["lag"])
                    peak_delivery = max(peak_delivery, current[DELIVERY]["lag"])
                    if raw_count >= count and current[RAW]["lag"] == 0:
                        if raw_empty is None:
                            raw_empty = tick
                        if delivery_count >= len(immediate) and current[DELIVERY]["lag"] == 0:
                            if delivery_empty is None:
                                delivery_empty = tick
                            last_progress = progress(db, stack.redis)
                            if (last_progress["events"], last_progress["sent_published"], last_progress["receipts"],
                                    last_progress["delayed"], last_progress["compensations"]) == (count, len(immediate), len(immediate), delayed, 0):
                                complete = now_ms() + clock["broker_minus_host_ms"]
                    append(directory / "samples.jsonl", {"epoch_ms": tick, "raw_appended": raw_count,
                           "delivery_appended": delivery_count, "offsets": current, "state": state, "progress": last_progress})
                    rc = process.poll()
                    if complete is not None:
                        after = stack.api("state", histogram="true")
                        redis_after = redis_stats(stack.redis)
                        break
                    if rc is not None:
                        exit_without_progress = exit_without_progress or time.monotonic()
                        if rc or (raw_count < count and time.monotonic() - exit_without_progress > 2):
                            break
                    time.sleep(max(0, POLL_SECONDS - (time.monotonic() - at)))
                else:
                    process.kill()
                try:
                    returncode = process.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill()
                    returncode = process.wait()
        finally:
            props.unlink(missing_ok=True)
        if complete is None:
            after = stack.api("state", histogram="true")
            redis_after = redis_stats(stack.redis)
        states.append(after)
        last = offsets(admin)
        raw = raw_records(directory, base, last)
        accepted, http = read_jtl(directory / "result.jtl")
        meters = meters_delta(before, after)
        decision_n = calls(meters, "pulseflow.campaign.decision")
        listener = after["listener"]
        validation = validate(db, stack.redis, rows, raw, accepted, listener, decision_n,
                              sum(last[DELIVERY]["end"]) - sum(base[DELIVERY]["end"]),
                              sum(last[RAW]["end"]) - sum(base[RAW]["end"]))
    decision = decision_histogram(before, after, decision_n)
    append_ms = max((row["append_ms"] for row in raw), default=None)
    elapsed = listener["elapsed_ns"] / 1e9
    redis = stats_delta(redis_before, redis_after)
    cache = cache_summary(meters, redis)
    cache.pop("redis_config_fills")  # frequency and consent use the same server during this experiment
    ok = returncode == 0 and http["samples"] == count and all(validation["checks"].values()) and complete is not None \
        and not any(v["lag"] for v in last.values()) and decision["complete"] and (directory / "report/index.html").is_file()
    result = {"ok": ok, "scenario": scenario, "mode": mode, "threads": threads, "repeat": repeat, "requests": count,
              "ramp_s": args.ramp, "interval_ms": args.interval, "fixture": fingerprint(rows), "http": http,
              "decision": decision, "kafka_tps": listener["completed"] / elapsed if elapsed else None,
              "listener_window_s": elapsed, "peak_raw_lag": peak_raw, "peak_delivery_lag": peak_delivery,
              "raw_kafka_drain_ms": raw_empty - append_ms if raw_empty is not None and append_ms else None,
              "delivery_kafka_drain_ms": delivery_empty - append_ms if delivery_empty is not None and append_ms else None,
              "business_drain_ms": complete - append_ms if complete is not None and append_ms else None,
              "business_success_rate": validation["decision_successes"] / count if ok else None,
              "last_append_ms": append_ms, "raw_empty_ms": raw_empty, "delivery_empty_ms": delivery_empty,
              "business_complete_ms": complete, "clock": clock, "end_offsets": last, "cache": cache,
              "redis_commands": redis, "meters": meters, "resources": resources(states), "validation": validation,
              "jmeter_exit_code": returncode, "files": directory.name}
    save(directory / "result.json", result)
    append(stack.out / "rounds.jsonl", result)
    print(f"  {name}: {count} requests, accepted {len(accepted)}, decision {decision_n}, ok={ok}", flush=True)
    if not ok:
        raise RuntimeError(f"End-to-end validation failed: {validation['checks']} JMeter exit={returncode}; see {directory}")


def prepare(stack):
    args = stack.args
    engine = jmeter_bin(args.jmeter_home)
    version = stack.command(engine + ["--version"])
    save(stack.out / "jmeter.json", {"version": version, "java": stack.command([engine[0], "-version"]),
         "binary_sha256": hashlib.sha256((args.jmeter_home / "bin/ApacheJMeter.jar").read_bytes()).hexdigest(),
         "raw_topic_timestamp_type": "LogAppendTime", "poll_seconds": POLL_SECONDS})
    admin = AdminClient({"bootstrap.servers": KAFKA})
    for future in admin.create_topics([NewTopic(RAW, num_partitions=4, replication_factor=1,
                                              config={"message.timestamp.type": "LogAppendTime"})],
                                     request_timeout=15).values():
        future.result(16)
    return admin, engine, secrets.token_hex(4)


def run_campaign_load(stack, admin, engine, run_key, mode):
    args = stack.args
    with connect_db() as db:
        seed(db, 10)
    round_run(stack, admin, engine, run_key, mode, 5, 100, 1, "smoke")
    if args.smoke:
        return
    round_run(stack, admin, engine, run_key, mode, 10, 400, 1, "pilot")
    for repeat in range(1, args.repeats + 1):
        for threads in args.threads:
            round_run(stack, admin, engine, run_key, mode, threads, args.requests, repeat, "formal")


def execute(stack):
    admin, engine, run_key = prepare(stack)
    for mode in stack.args.modes:
        stack.switch(mode, "candidate", consumers=True)
        run_campaign_load(stack, admin, engine, run_key, mode)
