"""Deterministic campaign data plus a business-state reset for the isolated database."""

import json


EVENT_TYPES = ("CONTENT_VIEW", "ADD_CART", "REMOVE_CART", "ORDER_PAID", "CLICK")
FIRST_CAMPAIGN = 1001
FIRST_RULE = FIRST_CAMPAIGN * 10 + 1
DELAYED_CAMPAIGN = 2001
EARLY = "2000-01-01 00:00:00"
LATE = "2099-01-01 00:00:00"
DELAY_SECONDS = 86_400


def events(size, mixed):
    for index in range(size):
        future = mixed and index % 4 == 2
        past = mixed and index % 4 == 3
        yield FIRST_CAMPAIGN + index, LATE if future else EARLY, EARLY if past else LATE, \
            0 if mixed and index == 1 else 3


def seed(db, size, mixed=False):
    configs = []
    rules = []
    for campaign, start, end, count in events(size, mixed):
        configs.append((campaign, f"P24 EVENT {campaign}", "EVENT", ",".join(EVENT_TYPES), None, start, end))
        conditions = [("cohort", "match" if campaign == FIRST_CAMPAIGN else f"campaign-{campaign}"),
                      ("category", "phase24"), ("source", "trial")]
        for priority, (key, value) in enumerate(conditions[:count], 1):
            rules.append((campaign * 10 + priority, campaign, key,
                          json.dumps({"propertyKey": key, "propertyValue": value}), priority))
    configs.append((DELAYED_CAMPAIGN, "P24 DELAYED", "DELAYED", "ADD_CART", DELAY_SECONDS, EARLY, LATE))
    if mixed:
        configs.append((DELAYED_CAMPAIGN + 1, "P24 DELAYED expired", "DELAYED", "ADD_CART", DELAY_SECONDS, EARLY, EARLY))
    with db.cursor() as cursor:
        cursor.execute("DELETE FROM campaign_rule")
        cursor.execute("DELETE FROM campaign")
        cursor.executemany("""INSERT INTO campaign (id, name, trigger_type, event_types, delay_seconds, start_time,
                           end_time, channel, message_template, status, user_daily_limit, campaign_weekly_limit)
                           VALUES (%s,%s,%s,%s,%s,%s,%s,'IN_APP','Phase 02.4','ACTIVE',3,1)""", configs)
        cursor.executemany("""INSERT INTO campaign_rule (id, campaign_id, rule_name, rule_config, priority,
                           enabled, rule_type) VALUES (%s,%s,%s,%s,%s,1,'EVENT')""", rules)


def reset_business(db, redis, first_user, count, dnd):
    # Only called after both consumer groups drain, on a freshly owned Compose project.
    with db.cursor() as cursor:
        for table in ("in_app_message", "delivery_task", "data_compensation_task", "attribution_task",
                      "attribution_record", "click_event", "user_metric_hourly", "user_event", "user_profile"):
            cursor.execute(f"TRUNCATE TABLE {table}")
        cursor.executemany("INSERT INTO user_profile (user_id, nickname) VALUES (%s,'Phase 02.4')",
                           [(first_user + i,) for i in range(count)])
    redis.flushdb()
    with redis.pipeline(transaction=False) as pipe:
        for i in range(count):
            if dnd(i):
                pipe.set(f"dnd:user:{first_user + i}", "1")
        pipe.execute()


def expect(signature, kind, size, mixed):
    actual = [(c["id"], [r[0] for r in c["rules"]]) for c in signature["events"]]
    expected = [(i, [i * 10 + j for j in range(1, n + 1)]) for i, start, end, n in events(size, mixed)
                if start == EARLY and end == LATE]
    delayed = [c["id"] for c in signature["delayed"]]
    if signature["candidates"] != size or actual != expected or delayed != ([DELAYED_CAMPAIGN] if kind == "ADD_CART" else []):
        raise RuntimeError(f"Different effective {kind} configuration: {actual}, delayed {delayed}")
