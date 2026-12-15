"""Create the headerless event_id/body CSV for the Phase 02.4 JMeter plan."""

import argparse
import csv
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import random
import re


CHINA = timezone(timedelta(hours=8))
WEIGHTS = {"CONTENT_VIEW": 62, "ADD_CART": 17, "REMOVE_CART": 7, "ORDER_PAID": 10, "CLICK": 4}
FIRST_USER = 8_024_000


def dnd(index):
    return index % 10 == 0


def generate(path, run_id, count, timestamp=None):
    if count < 1 or not re.fullmatch(r"[A-Za-z0-9-]{1,46}", run_id):
        raise ValueError("Set a positive request count and a run ID of 1–46 letters, digits or hyphens")
    types = [kind for kind, weight in WEIGHTS.items() for _ in range(weight)]
    types = (types * (count // 100 + 1))[:count]
    random.Random(2404).shuffle(types)
    stamp = timestamp or datetime.now(CHINA).replace(tzinfo=None, microsecond=0)
    rows = []
    with path.open("x", encoding="utf-8", newline="") as target:
        writer = csv.writer(target)
        for i, kind in enumerate(types):
            event_id = f"p24-{run_id}-{i:06}"
            properties = {"cohort": "match" if i % 4 == 0 else "control", "category": "phase24", "source": "trial"}
            if kind == "CONTENT_VIEW":
                properties["duration"] = 1000 + i % 60_000
            if kind in ("ADD_CART", "REMOVE_CART", "ORDER_PAID"):
                properties.update(cartItemId=f"P24-SKU-{i % 100}", price=(999 + i % 500) / 100)
            if kind == "ORDER_PAID":
                properties.update(orderId=f"order-{event_id}", price=(2990 + i % 1000) / 100)
            body = {"eventId": event_id, "eventType": kind, "userId": FIRST_USER + i,
                    "targetId": 900_000 + i % 100, "eventTime": stamp.isoformat(), "properties": properties}
            writer.writerow((event_id, json.dumps(body, separators=(",", ":"))))
            rows.append(body)
    return rows


def fingerprint(rows):
    logical = []
    for row in rows:
        props = {k: v for k, v in row["properties"].items() if k != "orderId"}
        logical.append((row["userId"], row["eventType"], row["targetId"], props))
    return hashlib.sha256(json.dumps(logical, sort_keys=True).encode()).hexdigest()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--requests", type=int, default=1600)
    args = parser.parse_args()
    rows = generate(args.out, args.run_id, args.requests)
    print(f"{len(rows)} requests, fixture SHA-256 {fingerprint(rows)}")
