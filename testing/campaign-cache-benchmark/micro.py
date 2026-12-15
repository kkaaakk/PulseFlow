"""Timed configuration reads and mergeable latency samples."""

from collections import Counter
from concurrent.futures import ThreadPoolExecutor, wait
import hashlib
import json
import math
import time

from fixture import EVENT_TYPES, expect, seed
from stack import APPS, append, connect_db, meters_delta, now_ms, redis_stats, resources, sql_count, stats_delta


MIXED_READS = "CONTENT_VIEW,ADD_CART,ORDER_PAID"


def bins_summary(bins):
    bins = sorted(bins)
    total = sum(n for _, n in bins)
    ranks = [math.ceil(total * p) for p in (0.50, 0.95, 0.99)]
    percentiles = [None, None, None]
    seen = 0
    for upper, count in bins:
        seen += count
        for index, rank in enumerate(ranks):
            if percentiles[index] is None and seen >= rank and rank > 0:
                percentiles[index] = upper
    return dict(zip(("p50", "p95", "p99"), percentiles), n=total)


def combine_histograms(samples):
    bins = Counter()
    for sample in samples:
        for upper, count in sample["histogram_ns"]:
            bins[upper] += count
    return bins_summary(bins.items())


def cache_summary(meters, redis):
    prefix = "pulseflow.campaign.config.redis.reads:"
    rh, rm, re = (round(meters.get(prefix + outcome + ".count", 0)) for outcome in ("hit", "miss", "error"))
    lh, lm = [round(meters.get(f"cache.gets:{outcome}.count", 0)) for outcome in ("hit", "miss")]
    return {"sql": sql_count(meters), "caffeine_hits": lh, "caffeine_misses": lm,
            "caffeine_hit_rate": lh / (lh + lm) if lh + lm else None,
            "redis_hits": rh, "redis_misses": rm, "redis_errors": re, "redis_reads": rh + rm + re,
            "redis_hit_rate": rh / (rh + rm + re) if rh + rm + re else None,
            "redis_config_fills": sum(redis.get(k, 0) for k in ("set", "setex", "psetex")),
            "redis_expired_keys": redis.get("expired_keys", 0)}


def signatures(stack, profile, mode, size, mixed, reference):
    data = {}
    for kind in EVENT_TYPES:
        signature = stack.api("signature", type=kind)
        expect(signature, kind, size, mixed)
        data[kind] = signature
    fingerprint = hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()
    key = (size, mixed)
    if reference.setdefault(key, fingerprint) != fingerprint:
        raise RuntimeError("Configuration content or rule ordering differs between modes")
    append(stack.out / "signatures.jsonl", {"mode": mode, "ttl": profile, "size": size, "mixed": mixed,
                                           "sha256": fingerprint, "configurations": data})


def timed_read(stack, threads, *, seconds=0, operations=0, events=MIXED_READS, services=(APPS[0],)):
    args = {"threads": threads, "millis": int(seconds * 1000), "operations": operations, "events": events}
    initial = {service: stack.api("state", service=service) for service in services}
    traces = {service: [{"epoch_ms": now_ms(), "state": initial[service]}] for service in services}
    redis_before = redis_stats(stack.redis)
    if len(services) > 1:
        args["startAt"] = round(now_ms() + 400)
    with ThreadPoolExecutor(max_workers=len(services)) as executor:
        futures = {service: executor.submit(stack.api, "read", service=service, method="POST",
                                            timeout=seconds + 45, **args) for service in services}
        while wait(futures.values(), timeout=1).not_done:
            for service in services:
                traces[service].append({"epoch_ms": now_ms(), "state": stack.api("state", service=service)})
        results = {service: future.result() for service, future in futures.items()}
    redis_after = redis_stats(stack.redis)
    final = {service: stack.api("state", service=service) for service in services}
    totals = Counter()
    for service in services:
        traces[service].append({"epoch_ms": now_ms(), "state": final[service]})
        totals.update(meters_delta(initial[service], final[service]))
    redis = stats_delta(redis_before, redis_after)
    combined = combine_histograms([result["success"] for result in results.values()])
    n = combined["n"]
    if len(services) == 1:
        elapsed = results[services[0]]["elapsed_ns"] / 1e9
    else:
        start = min(result["start_epoch_ms"] for result in results.values())
        end = max(result["start_epoch_ms"] + result["elapsed_ns"] / 1e6 for result in results.values())
        elapsed = (end - start) / 1000
    failures = sum(result["failure"]["n"] for result in results.values())
    cache = cache_summary(totals, redis)
    return {"ok": n > 0 and failures == cache["redis_errors"] == 0,
            "success": n, "failures": failures, "elapsed_s": elapsed, "tps": n / elapsed,
            "p50_ms": combined["p50"] / 1e6 if n else None, "p95_ms": combined["p95"] / 1e6 if n else None,
            "p99_ms": combined["p99"] / 1e6 if n else None,
            "mean_ms": (sum(r["success"]["mean_ns"] * r["success"]["n"] for r in results.values()) / n / 1e6) if n else None,
            "cache": cache, "sql_per_op": cache["sql"] / n if n else None, "meters": dict(totals),
            "redis_commands": redis, "instances": results, "samples": traces,
            "resources": {service: resources([entry["state"] for entry in samples]) for service, samples in traces.items()}}


def prime(stack, services=(APPS[0],), events=MIXED_READS):
    for service in services:
        for kind in events.split(","):
            stack.api("signature", service=service, type=kind)


def execute(stack):
    args = stack.args
    reference = {}
    for profile in args.profiles:
        for mode in args.modes:
            stack.switch(mode, profile)
            print(f"Java {profile} {mode}", flush=True)
            with connect_db() as db:
                seed(db, 10)
            stack.api("clear", method="POST")
            signatures(stack, profile, mode, 10, False, reference)
            warm = timed_read(stack, 16, seconds=12 if not args.smoke else 2)
            append(stack.out / "warmups.jsonl", {"mode": mode, "ttl": profile, **warm})
            if not warm["ok"]:
                raise RuntimeError("Warmup produced read failures")
            if profile == "hot":
                cases = [(10, False, n, "hot", args.repeats) for n in args.threads]
                if not args.smoke:
                    cases += [(n, False, 16, "hot", 3) for n in (3, 50)]
                    cases += [(10, True, 16, "hot", 3)]
                cases += [(10, False, n, "cold", args.repeats) for n in (1, 16)]
            else:
                cases = [(10, False, 16, "periodic", 3 if profile == "equal" else 2)]
            fixture = (10, False)
            for size, mixed, threads, scenario, repetitions in cases:
                if fixture != (size, mixed):
                    with connect_db() as db:
                        seed(db, size, mixed)
                    stack.api("clear", method="POST")
                    signatures(stack, profile, mode, size, mixed, reference)
                    fixture = (size, mixed)
                for repeat in range(1, repetitions + 1):
                    stack.api("clear", method="POST")
                    if scenario != "cold":
                        prime(stack)
                    if scenario == "cold":
                        result = timed_read(stack, threads, operations=1, events="ADD_CART")
                    else:
                        seconds = (16 if profile == "equal" else 66) if scenario == "periodic" else args.hot_seconds
                        result = timed_read(stack, threads, seconds=seconds)
                    row = {"mode": mode, "ttl": profile, "scenario": scenario, "candidates": size,
                           "mixed": mixed, "threads": threads, "repeat": repeat, **result}
                    append(stack.out / "rounds.jsonl", row)
                    print(f"  {scenario} {size:2} {threads:2}t r{repeat}: n={row['success']} "
                          f"p95={row['p95_ms']} ms SQL={row['cache']['sql']}", flush=True)
                    if not row["ok"]:
                        raise RuntimeError("Configuration read failed; see rounds.jsonl")
