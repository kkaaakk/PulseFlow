"""Extend the same synthetic window fixture to 1k, 10k or 50k accounts."""

from datetime import date
import hashlib
import json
import shutil
import time

import pymysql

BASE_USER = 4_000_000
SCALES = (1_000, 10_000, 50_000)

INSERT_RAW = """
INSERT INTO user_event(event_id,user_id,event_type,target_id,event_time,received_at,effective_event_time,
                       clock_skew,properties)
SELECT CONCAT('window-bench-',u,'-',s), %s+1+u, kind, 900000+MOD(u+s,10000), t,t,t,0,
       CASE kind
         WHEN 'ORDER_PAID' THEN JSON_OBJECT('price', CAST(MOD(u*17+s*13,20000)/100 AS DECIMAL(12,2)),
             'orderId', CASE WHEN s < 2 THEN 'outside-order'
                             WHEN s < 4 THEN 'inside-order'
                             WHEN MOD(s,7)=0 THEN NULL ELSE CONCAT('order-',s DIV 2) END)
         WHEN 'CONTENT_VIEW' THEN JSON_OBJECT('duration', 1000+MOD(u*13+s,5000))
         WHEN 'ADD_CART' THEN JSON_OBJECT('cartItemId', CONCAT('product-',MOD(s,17)))
         WHEN 'REMOVE_CART' THEN JSON_OBJECT('cartItemId', CONCAT('product-',MOD(s,17)))
         ELSE JSON_OBJECT('category','benchmark') END
FROM (
    SELECT u,s,kind, TIMESTAMP(%s) - INTERVAL day_age DAY
                  + INTERVAL IF(day_age=0,0,MOD(u*7+(s DIV 9)*5,24)) HOUR
                  + INTERVAL MOD(s*37,3600) SECOND AS t
    FROM (
        SELECT a.n AS u, b.n AS s,
               CASE WHEN MOD(a.n,4)<2 AND b.n<4 THEN 'ORDER_PAID'
                    WHEN roll<62 THEN 'CONTENT_VIEW'
                    WHEN roll<79 THEN 'ADD_CART'
                    WHEN roll<86 THEN 'REMOVE_CART'
                    WHEN roll<96 AND MOD(a.n,4)<2 THEN 'ORDER_PAID'
                    WHEN roll<96 THEN 'CONTENT_VIEW'
                    ELSE 'CLICK' END AS kind,
               CASE WHEN MOD(a.n,4)<2 AND b.n=0 THEN 30
                    WHEN MOD(a.n,4)<2 AND b.n=1 THEN 0
                    WHEN MOD(a.n,4)<2 AND b.n=2 THEN 5
                    WHEN MOD(a.n,4)<2 AND b.n=3 THEN 3
                    ELSE MOD(a.n*13+(b.n DIV 9)*3,34) END AS day_age
        FROM bench_numbers a
        JOIN bench_numbers b ON b.n < 200 AND b.n < IF(MOD(a.n,20)=0,200,100)
        JOIN (SELECT n, MOD(n*73,100) AS roll FROM bench_numbers WHERE n<200) mask ON mask.n=b.n
        WHERE a.n >= %s AND a.n < %s AND MOD(a.n,20)<>19
    ) clock_and_type
) facts
"""
INSERT_HOURLY = """
INSERT INTO user_metric_hourly(user_id,metric_hour,event_type,event_count,duration_sum,amount_sum)
SELECT user_id,CAST(DATE_FORMAT(effective_event_time,'%%Y-%%m-%%d %%H:00:00') AS DATETIME),
       event_type,COUNT(*), SUM(COALESCE(CAST(properties->>'$.duration' AS SIGNED),0)),
       SUM(COALESCE(CAST(properties->>'$.price' AS DECIMAL(12,2)),0))
FROM user_event WHERE user_id >= %s AND user_id < %s AND event_id LIKE 'window-bench-%%'
GROUP BY 1,2,3
"""


def seed(size: int, anchor: date, out, disk_path):
    if size not in SCALES:
        raise ValueError("Choose 1000, 10000 or 50000 accounts")
    started = time.monotonic()
    with pymysql.connect(host="127.0.0.1", port=23306, user="test", password="test",
                         database="pulseflow_test", autocommit=True, read_timeout=180) as db, db.cursor() as cur:
        cur.execute("SELECT COUNT(*), COALESCE(MIN(user_id),0), COALESCE(MAX(user_id),0) FROM user_profile")
        existing, minimum, maximum = cur.fetchone()
        cur.execute("SELECT COUNT(*) FROM campaign")
        if cur.fetchone()[0] or existing not in (0, *SCALES) or existing >= size:
            raise RuntimeError("Expected an empty test campaign table and an earlier benchmark scale")
        if existing and (minimum != BASE_USER + 1 or maximum != BASE_USER + existing):
            raise RuntimeError("User range does not belong to the fixture")
        cur.execute("SELECT COUNT(*), COALESCE(SUM(event_id NOT LIKE 'window-bench-%'),0) FROM user_event")
        if cur.fetchone() != (existing*100, 0):
            raise RuntimeError("Existing events do not match the previous fixture scale")

        cur.execute("CREATE TABLE IF NOT EXISTS bench_numbers(n INT PRIMARY KEY)")
        digits = "(" + " UNION ALL ".join(f"SELECT {i} n" for i in range(10)) + ")"
        number = "+".join(f"{alias}.n*{10**index}" for index, alias in enumerate("abcde"))
        source = " CROSS JOIN ".join(f"{digits} {alias}" for alias in "abcde")
        cur.execute(f"INSERT IGNORE INTO bench_numbers(n) SELECT {number} FROM {source}")
        cur.execute("INSERT INTO user_profile(user_id,status) SELECT %s+1+n,1 "
                    "FROM bench_numbers WHERE n >= %s AND n < %s ORDER BY n", (BASE_USER, existing, size))
        for start in range(existing, size, 1000):
            if shutil.disk_usage(disk_path).free < 4 * 1024**3:
                raise RuntimeError("Fixture seeding stopped at the 4 GiB host free-disk floor")
            stop = min(start + 1000, size)
            cur.execute(INSERT_RAW, (BASE_USER, anchor.isoformat(), start, stop))
            if cur.rowcount != (stop - start) * 100:
                raise RuntimeError(f"Unexpected raw fact count for accounts [{start}, {stop})")
            cur.execute(INSERT_HOURLY, (BASE_USER+1+start, BASE_USER+1+stop))
            print(f"fixture accounts={stop}/{size}", flush=True)

        cur.execute("ANALYZE TABLE user_event,user_metric_hourly,user_profile")
        analyze = cur.fetchall()
        cur.execute("""SELECT event_type, COUNT(*), SUM(COALESCE(CAST(properties->>'$.duration' AS SIGNED),0)),
                          SUM(COALESCE(CAST(properties->>'$.price' AS DECIMAL(12,2)),0))
                     FROM user_event GROUP BY event_type ORDER BY event_type""")
        by_type = cur.fetchall()
        cur.execute("""SELECT event_type, SUM(event_count), SUM(duration_sum), SUM(amount_sum)
                     FROM user_metric_hourly GROUP BY event_type ORDER BY event_type""")
        hourly = cur.fetchall()
        cur.execute("SELECT COUNT(*) FROM user_metric_hourly")
        count_hourly = cur.fetchone()[0]
        cur.execute("SELECT event_id,user_id,event_type,effective_event_time,properties FROM user_event ORDER BY id LIMIT 40")
        sample = cur.fetchall()
        cur.execute("SELECT MIN(effective_event_time), MAX(effective_event_time), COUNT(DISTINCT user_id) FROM user_event")
        coverage = cur.fetchone()
        manifest = {
            "anchor": anchor.isoformat(), "users": size, "event_count": sum(r[1] for r in by_type),
            "hourly_rows": count_hourly, "event_type_count_duration_amount": by_type,
            "hourly_type_count_duration_amount": hourly, "hourly_totals_equal": by_type == hourly,
            "min_time_max_time_users_with_facts": coverage, "sample_first_40": sample,
            "sample_json_sha256": hashlib.sha256(json.dumps(sample, default=str).encode()).hexdigest(),
            "analyze": analyze, "seeding_seconds": time.monotonic() - started,
        }
        out.write_text(json.dumps(manifest, indent=2, default=str) + "\n", encoding="utf-8")
        if by_type != hourly or manifest["event_count"] != size*100:
            raise RuntimeError("Unexpected synthetic fixture totals")
