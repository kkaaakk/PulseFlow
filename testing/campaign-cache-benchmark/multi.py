"""Two JVMs with independent local caches using the same isolated MySQL and Redis."""

from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import time

from fixture import FIRST_CAMPAIGN, FIRST_RULE, seed
from micro import cache_summary, combine_histograms, prime, signatures, timed_read
from stack import APPS, append, connect_db, meters_delta, redis_stats, stats_delta


KEY = "campaign:config:EVENT:CONTENT_VIEW"
TOPIC = "campaign:config-invalidation"


def clear_both(stack):
    for app in APPS:
        stack.api("clear", method="POST", service=app)
    time.sleep(0.10)
    if list(stack.redis.scan_iter(match="campaign:config:*")):
        raise RuntimeError("Cold setup left a shared configuration key")


def restart(stack):
    previous = stack.api("state", service=APPS[1])["process"]
    stack.command(stack.compose + ["stop", "--timeout", "4", APPS[1]])
    stack.api("clear", method="POST")
    prime(stack, events="CONTENT_VIEW")
    initial_ttl = stack.redis.pttl(KEY)
    start = time.monotonic()
    stack.command(stack.compose + ["start", APPS[1]])
    ready = stack.ready(APPS[1])
    startup = (time.monotonic() - start) * 1000
    ttl_before_read = stack.redis.pttl(KEY)
    first = timed_read(stack, 1, operations=1, events="CONTENT_VIEW", services=(APPS[1],))
    after_first_ttl = stack.redis.pttl(KEY)
    rewarm = timed_read(stack, 1, operations=16, events="CONTENT_VIEW", services=(APPS[1],))
    return {"ok": ready["process"] != previous and first["ok"] and rewarm["ok"],
            "prior_process": previous, "new_process": ready["process"], "startup_ms": startup,
            "redis_ttl_before_start_ms": initial_ttl, "redis_ttl_before_first_read_ms": ttl_before_read,
            "redis_ttl_after_first_read_ms": after_first_ttl, "p95_ms": first["p95_ms"],
            "first_read_ms": first["p95_ms"], "cache": first["cache"], "first": first, "rewarm": rewarm}


def notification(pubsub, redis):
    # Use the Redis server clock, the same VM clock as the writer and both readers.
    message = pubsub.get_message(ignore_subscribe_messages=True, timeout=1.5)
    if message and message["type"] == "message":
        second, micros = redis.time()
        return {"channel": message["channel"].decode(), "sender": message["data"].decode(),
                "observed_ms": second * 1000 + micros / 1000}
    return None


def invalidate(stack, mode):
    clear_both(stack)
    prime(stack, APPS, "CONTENT_VIEW")
    ttl_before = stack.redis.pttl(KEY)
    for app in APPS:
        old = stack.api("signature", service=app, type="CONTENT_VIEW")
        if not any(rule[0] == FIRST_RULE for campaign in old["events"] for rule in campaign["rules"]):
            raise RuntimeError(f"{app} did not observe the old rule before update")
    initial = {app: stack.api("state", service=app) for app in APPS}
    try:
        with stack.redis.pubsub() as pubsub, ThreadPoolExecutor(max_workers=3) as executor:
            pubsub.subscribe(TOPIC)
            subscription = pubsub.get_message(timeout=2)
            if not subscription or subscription["type"] != "subscribe":
                raise RuntimeError("Redis did not acknowledge the experiment's Pub/Sub subscription")
            subscribed = stack.redis.pubsub_numsub(TOPIC)[0][1]
            before = redis_stats(stack.redis)
            message = executor.submit(notification, pubsub, stack.redis)
            update = stack.api("rule", method="POST", id=FIRST_RULE, enabled="false")
            ttl_after = stack.redis.pttl(KEY)
            pending = {app: executor.submit(stack.api, "observe-rule", service=app,
                                           id=FIRST_RULE, campaign=FIRST_CAMPAIGN, timeout=10) for app in APPS}
            observed = {app: future.result() for app, future in pending.items()}
            publication = message.result()
            redis = stats_delta(before, redis_stats(stack.redis))
        totals = Counter()
        for app in APPS:
            totals.update(meters_delta(initial[app], stack.api("state", service=app)))
        hist = combine_histograms([item["latency"] for item in observed.values()])
        local = mode != "REDIS"
        remote = mode != "CAFFEINE"
        valid = update["changed"] and all(item["seen_new_rule_set"] for item in observed.values()) and \
            (publication is not None) == local and subscribed == (3 if local else 1) and \
            (ttl_before > 0 if remote else ttl_before == -2) and ttl_after == -2
        elapsed = {app: max(0, item["observed_ms"] - update["returned_ms"]) for app, item in observed.items()}
        return {"ok": valid, "writer": update, "subscribers_with_observer": subscribed, "notification": publication,
                "redis_ttl_before_update_ms": ttl_before, "redis_ttl_before_reload_ms": ttl_after,
                "observations": observed, "reload_ms_after_writer_return": elapsed, "recovery_ms": max(elapsed.values()),
                "p95_ms": hist["p95"] / 1e6, "cache": cache_summary(totals, redis), "redis_commands": redis,
                "meters": dict(totals)}
    finally:
        restored = stack.api("rule", method="POST", id=FIRST_RULE, enabled="true")
        if not restored["changed"]:
            raise RuntimeError("Failed to restore the fixture rule")


def record(stack, result, mode, profile, repeat, scenario):
    append(stack.out / "rounds.jsonl", {"mode": mode, "ttl": profile, "repeat": repeat, "scenario": scenario, **result})
    print(f"  {scenario} {mode} {profile} r{repeat}: p95={result['p95_ms']} ms SQL={result['cache']['sql']}", flush=True)
    if not result["ok"]:
        raise RuntimeError(f"{scenario} failed; see rounds.jsonl")


def execute(stack):
    args = stack.args
    reference = {}
    for profile in args.profiles:
        for mode in args.modes:
            stack.switch(mode, profile, instances=2)
            with connect_db() as db:
                seed(db, 10)
            clear_both(stack)
            signatures(stack, profile, mode, 10, False, reference)
            warm = timed_read(stack, 8, seconds=2 if args.smoke else 12, services=APPS)
            append(stack.out / "warmups.jsonl", {"mode": mode, "ttl": profile, **warm})
            if not warm["ok"]:
                raise RuntimeError("Two-instance warmup failed")
            for repeat in range(1, args.repeats + 1):
                clear_both(stack)
                prime(stack, APPS)
                duration = 3 if args.smoke else (16 if profile == "equal" else 35)
                stable = timed_read(stack, args.threads[0], seconds=duration, services=APPS)
                record(stack, stable, mode, profile, repeat, "steady")
                clear_both(stack)
                cold = timed_read(stack, args.threads[0], operations=1, events="ADD_CART", services=APPS)
                record(stack, cold, mode, profile, repeat, "simultaneous-cold")
                record(stack, invalidate(stack, mode), mode, profile, repeat, "writer-invalidation")
                record(stack, restart(stack), mode, profile, repeat, "process-restart")
