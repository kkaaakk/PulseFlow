"""Retest the final Caffeine implementation with the Phase 02.4 fixture and measurement code."""

import argparse
from pathlib import Path
import traceback

from fixture import seed
from micro import prime, signatures, timed_read
from stack import APPS, Stack, append, connect_db


CACHE = "CAFFEINE"


def start_app(stack, profile, ttl_seconds, consumers=False):
    app = APPS[0]
    stack.env.update(PHASE24_LOCAL_TTL=f"{ttl_seconds}s", PHASE24_CONSUME=str(consumers).lower())
    stack.command(stack.compose + ["up", "-d", "--pull", "never", "--no-deps", "--force-recreate", app])
    state = stack.ready(app)
    if (state["implementation"], state["local_max_size"], state["local_ttl_ms"],
            state["meters"].get("hikaricp.connections.max.value")) != (CACHE, 100, ttl_seconds * 1000, 20):
        raise RuntimeError("Startup state does not match the Caffeine configuration or pool cap")
    append(stack.out / "switches.jsonl", {"mode": CACHE, "profile": profile, "consume": consumers,
           "states": {app: state}, "containers": stack.describe(("redis", app)),
           "java": stack.command(stack.compose + ["exec", "-T", app, "java", "-version"])})


def java_retest(stack):
    reference = {}
    for profile, ttl, workloads in (("hot", 180, (("hot", 3, 5), ("cold", 0, 3))),
                                    ("candidate", 5, (("periodic", 66, 3),))):
        start_app(stack, profile, ttl)
        with connect_db() as db:
            seed(db, 10)
        stack.api("clear", method="POST")
        signatures(stack, profile, CACHE, 10, False, reference)
        warm = timed_read(stack, 16, seconds=12)
        append(stack.out / "warmups.jsonl", {"mode": CACHE, "ttl": profile, **warm})
        if not warm["ok"]:
            raise RuntimeError("Warmup failed; see warmups.jsonl")
        for scenario, seconds, rounds in workloads:
            for repeat in range(1, rounds + 1):
                stack.api("clear", method="POST")
                if scenario == "cold":
                    result = timed_read(stack, 16, operations=1, events="ADD_CART")
                else:
                    prime(stack)
                    result = timed_read(stack, 16, seconds=seconds)
                append(stack.out / "rounds.jsonl", {"mode": CACHE, "ttl": profile, "scenario": scenario,
                       "candidates": 10, "mixed": False, "threads": 16, "repeat": repeat, **result})
                print(f"  {scenario} r{repeat}: n={result['success']} p95={result['p95_ms']} ms "
                      f"SQL={result['cache']['sql']}", flush=True)
                valid_cache = {
                    "hot": result["cache"]["sql"] == 0 and result["cache"]["caffeine_hit_rate"] == 1,
                    "cold": result["success"] == 16 and result["cache"]["sql"] == 2,
                    "periodic": result["cache"]["sql"] > 0,
                }[scenario]
                if not result["ok"] or not valid_cache:
                    raise RuntimeError("Unexpected configuration read evidence; see rounds.jsonl")


def jmeter_retest(stack):
    from e2e import prepare, run_campaign_load

    admin, engine, run_key = prepare(stack)
    start_app(stack, "candidate", 5, consumers=True)
    run_campaign_load(stack, admin, engine, run_key, CACHE)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("java", "jmeter"))
    parser.add_argument("--project", required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--build", type=Path, required=True)
    parser.add_argument("--context", default="desktop-linux")
    parser.add_argument("--image", default="eclipse-temurin:17-jre-jammy")
    parser.add_argument("--jmeter-home", type=Path)
    parser.add_argument("--threads", type=int, nargs="+", choices=(100, 200), default=[100, 200])
    parser.add_argument("--repeats", type=int, default=3)
    parser.set_defaults(requests=1600, ramp=1, interval=50, smoke=False)
    args = parser.parse_args()
    if args.phase == "jmeter" and (not args.jmeter_home or args.repeats < 1):
        parser.error("Set --jmeter-home and a positive --repeats for the JMeter retest")
    stack = Stack(args)
    try:
        stack.start()
        (java_retest if args.phase == "java" else jmeter_retest)(stack)
        if list(stack.redis.scan_iter(match="campaign:config:*")):
            raise RuntimeError("The final implementation wrote campaign configuration values to Redis")
    except Exception:
        (stack.out / "failure.log").write_text(traceback.format_exc(), encoding="utf-8")
        raise
    finally:
        stack.close()


if __name__ == "__main__":
    main()
