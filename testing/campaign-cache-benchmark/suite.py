"""Run the Phase 02.4 experiments against an isolated Docker Compose project."""

import argparse
import importlib
from pathlib import Path
import traceback

from stack import MODES, PROFILES, Stack


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("java", "jmeter", "multi"))
    parser.add_argument("--project", required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--build", type=Path, required=True)
    parser.add_argument("--context", default="desktop-linux")
    parser.add_argument("--image", default="eclipse-temurin:17-jre-jammy")
    parser.add_argument("--modes", choices=MODES, nargs="+", default=list(MODES))
    parser.add_argument("--profiles", choices=PROFILES, nargs="+")
    parser.add_argument("--threads", type=int, nargs="+")
    parser.add_argument("--repeats", type=int)
    parser.add_argument("--hot-seconds", type=float, default=5)
    parser.add_argument("--smoke", action="store_true")
    parser.add_argument("--jmeter-home", type=Path)
    parser.add_argument("--requests", type=int, default=1600)
    parser.add_argument("--interval", type=int, default=50)
    parser.add_argument("--ramp", type=int, default=1)
    args = parser.parse_args()
    if args.phase == "jmeter" and not args.jmeter_home:
        parser.error("--jmeter-home is required for JMeter")
    if args.phase == "jmeter" and args.requests % 100:
        parser.error("--requests must be a multiple of 100 for the fixed event distribution")
    if args.phase == "multi" and args.modes == list(MODES):
        args.modes = list(MODES[2:])
    if args.phase == "multi" and any(mode not in MODES[2:] for mode in args.modes):
        parser.error("Multi-instance comparisons require one of the three cache modes")
    args.threads = args.threads or {"java": [1, 4, 16, 32], "jmeter": [20, 50, 100, 200], "multi": [8]}[args.phase]
    args.repeats = args.repeats or (1 if args.smoke else 5 if args.phase == "java" else 3)
    args.profiles = args.profiles or ({"java": ["hot"] if args.smoke else ["hot", "equal", "candidate"],
                                      "jmeter": ["candidate"], "multi": ["equal", "candidate"]}[args.phase])
    if args.repeats < 1 or min(args.threads) < 1 or args.hot_seconds <= 0 or args.requests < 100:
        parser.error("Set positive workload parameters")
    module = importlib.import_module({"java": "micro", "jmeter": "e2e", "multi": "multi"}[args.phase])
    stack = Stack(args)
    try:
        stack.start()
        module.execute(stack)
    except Exception:
        (stack.out / "failure.log").write_text(traceback.format_exc(), encoding="utf-8")
        raise
    finally:
        stack.close()


if __name__ == "__main__":
    raise SystemExit("Run the five-mode suite from commit 9e8cd68. For the final Caffeine implementation, use retest.py.")
