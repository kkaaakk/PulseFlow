"""Synthetic history only. Executed by start-demo, never by the MCP server."""

import argparse
import json
from datetime import datetime, timedelta, timezone

from demo import compose, directory

ZONE = timezone(timedelta(hours=8))
MESSAGE = "欢迎回到澄露护肤，探索适合你的日常护理方案。"


def query(test, sql):
    # No published MySQL port. The caller can only choose one of our two projects.
    raw = compose(
        test,
        "exec",
        "-T",
        "mysql",
        "sh",
        "-c",
        'MYSQL_PWD="$MYSQL_PASSWORD" mysql --default-character-set=utf8mb4 '
        '-N -B -u "$MYSQL_USER" pulseflow_test',
        sql=sql.encode("utf-8"),
        capture=True,
    )
    return [row.split("\t") for row in raw.decode("utf-8").splitlines()]


def synthetic_rows(monday, today):
    """Generate deterministic identifiers. Only dates are refreshed on subsequent runs."""

    def insert(table, **values):
        def encode(value):
            if value is None:
                return "NULL"
            if isinstance(value, datetime):
                return value.strftime("'%Y-%m-%d %H:%M:%S'")
            if isinstance(value, dict):
                value = json.dumps(value, ensure_ascii=False)
            if isinstance(value, str):
                return "CONVERT(X'" + value.encode().hex() + "' USING utf8mb4)"
            return str(value)

        # Fixtures are constants and computed dates, never external tools or user parameters.
        fields = ",".join(values)
        data = ",".join(map(encode, values.values()))
        updated = [k for k, v in values.items() if isinstance(v, datetime) or k == "dsl_json"]
        update = ",".join(f"{k}=VALUES({k})" for k in updated)
        statements.append(
            f"INSERT INTO {table}({fields}) VALUES({data})"
            + (" ON DUPLICATE KEY UPDATE " + update if update else " ON DUPLICATE KEY UPDATE id=id")
            + ";"
        )

    def event(key, user, kind, at, **extra):
        insert(
            "user_event",
            event_id=key,
            user_id=user,
            event_type=kind,
            event_time=at,
            received_at=at,
            effective_event_time=at,
            **extra,
        )

    statements = []
    for i, days in enumerate([3, 1, 2, 3, 1, 0, 4, 3, 4, 5, 1, 4], start=1):
        user = 71000 + i
        insert("user_profile", user_id=user, status=int(i != 12))
        for day in range(1, days + 1):
            event(
                f"wb-cart-{i}-{day}",
                user,
                "ADD_CART",
                today - timedelta(days=day) + timedelta(hours=8),
                target_id=day,
            )

    for edition, (sends, successes, clicks, purchases) in enumerate(
        [(5, 4, 2, [2, 0]), (6, 5, 3, [1, 1, 0])], start=1
    ):
        at = monday + timedelta(days=1 if edition == 1 else 4, hours=10)
        preview = at - timedelta(hours=1)
        name = f"澄露护肤·会员召回第{edition}期"
        cid, did = 7300 + edition, 7400 + edition
        dsl = {
            "schemaVersion": 1,
            "campaignName": name,
            "objective": "RETENTION",
            "audience": {
                "logic": "AND",
                "conditions": [
                    {"field": field, "operator": op, "value": value, "valueType": "INTEGER"}
                    for field, op, value in [("activeDays7d", "GTE", 2), ("orderCount30d", "EQ", 0)]
                ],
            },
            "messageContent": MESSAGE,
            "channel": "IN_APP",
            "promotionFacts": [],
            "schedule": {"type": "ONCE", "sendAt": at.isoformat(), "timezone": "Asia/Shanghai"},
            "frequencyCap": {"maxTimes": 1, "windowHours": 24},
        }
        insert(
            "campaign_ai_draft",
            id=did,
            root_id=did,
            operator_id=1024,
            request_id=f"wb-fixture-{edition}",
            source_text="合成历史活动",
            schema_version=1,
            dsl_json=dsl,
            validation_status="CONFIRMED",
            estimated_audience_count=6,
            confirmed_campaign_id=cid,
            confirmed_at=preview,
            created_at=preview,
            preview_at=preview,
        )
        insert(
            "campaign",
            id=cid,
            name=name,
            trigger_type="SCHEDULED",
            channel="IN_APP",
            created_by=1024,
            source_draft_id=did,
            business_version=1,
            approved_version=1,
            approval_status="APPROVED",
            reviewed_by=1,
            reviewed_at=preview,
            status="CLOSED",
            start_time=at,
            last_trigger_at=at,
            created_at=preview,
            end_time=at + timedelta(minutes=5),
        )
        insert(
            "campaign_execution",
            id=7500 + edition,
            campaign_id=cid,
            scheduled_at=at,
            started_at=at,
            finished_at=at + timedelta(minutes=5),
            status="DONE",
            created_at=at,
        )
        for index in range(6):
            user = 71001 + index + 6 * (edition - 1)
            task = 7600 + edition * 10 + index
            success = index < successes
            status = "SENT" if success else ("FAILED" if index < sends else "CANCELLED")
            insert(
                "delivery_task",
                id=task,
                campaign_id=cid,
                user_id=user,
                channel="IN_APP",
                dedup_key=f"wb-task-{task}",
                status=status,
                dispatch_status="PUBLISHED",
                first_send_attempt_at=at if index < sends else None,
                sent_at=at if success else None,
                created_at=at,
            )
            if success:
                insert(
                    "in_app_message",
                    business_key=task,
                    user_id=user,
                    campaign_id=cid,
                    content=MESSAGE,
                    created_at=at,
                )
            if index >= clicks:
                continue
            clicked = at + timedelta(minutes=10)
            key = f"wb-click-{task}"
            event(
                key,
                user,
                "CLICK",
                clicked,
                marketing_trusted=1,
                marketing_click_status="VALID",
                properties={"taskId": task},
            )
            insert(
                "click_event",
                id=task,
                user_id=user,
                task_id=task,
                click_time=clicked,
                source_event_id=key,
            )
            for n in range(purchases[index]):
                paid = at + timedelta(minutes=20 + n)
                order = f"wb-paid-{task}-{n}"
                event(order, user, "ORDER_PAID", paid, properties={"orderId": order, "amount": 0})
                insert(
                    "attribution_record",
                    click_event_id=task,
                    target_event_id=order,
                    user_id=user,
                    campaign_id=cid,
                    task_id=task,
                    credited_at=paid,
                )
    return "\n".join(statements)


# Refresh only the reserved synthetic users from the actual event rows. Synthetic orders are free.
WINDOWS = """
INSERT INTO user_behavior_summary
  (user_id,metric_type,metric_value,calculated_at,window_start,window_end)
SELECT p.user_id,m.metric,
       CASE m.metric
         WHEN 'active_days_7d' THEN COUNT(DISTINCT IF(e.event_type='ADD_CART'
           AND e.effective_event_time>=CURDATE()-INTERVAL 6 DAY,
           DATE(e.effective_event_time), NULL))
         WHEN 'order_count_30d' THEN COUNT(DISTINCT e.paid_order_id)
         ELSE 0 END,
       NOW(), CURDATE() - INTERVAL m.days_back DAY, CURDATE() + INTERVAL 1 DAY
FROM user_profile p
CROSS JOIN (SELECT 'active_days_7d' metric, 6 days_back
            UNION ALL SELECT 'order_count_30d',29 UNION ALL SELECT 'spend_30d',29) m
LEFT JOIN user_event e ON e.user_id=p.user_id
  AND e.effective_event_time>=CURDATE()-INTERVAL 29 DAY AND e.effective_event_time<=NOW()
WHERE p.user_id BETWEEN 71001 AND 71012
GROUP BY p.user_id,m.metric,m.days_back
ON DUPLICATE KEY UPDATE metric_value=VALUES(metric_value), calculated_at=NOW(),
    window_start=VALUES(window_start),window_end=VALUES(window_end);
"""

REPORT = """
SELECT COUNT(*),SUM(p.status=1 AND a.metric_value>=2 AND b.metric_value=0)
FROM user_profile p
JOIN user_behavior_summary a ON a.user_id=p.user_id AND a.metric_type='active_days_7d'
JOIN user_behavior_summary b ON b.user_id=p.user_id AND b.metric_type='order_count_30d'
WHERE p.user_id BETWEEN 71001 AND 71012;
SELECT c.id,c.name,c.start_time,d.estimated_audience_count,COUNT(*),
       SUM(t.first_send_attempt_at IS NOT NULL),SUM(t.status='SENT' AND t.sent_at IS NOT NULL),
       (SELECT COUNT(DISTINCT e.user_id) FROM click_event e JOIN delivery_task x
        ON x.id=e.task_id WHERE x.campaign_id=c.id),
       (SELECT COUNT(DISTINCT user_id) FROM attribution_record WHERE campaign_id=c.id),
       (SELECT COUNT(*) FROM attribution_record WHERE campaign_id=c.id)
FROM campaign c JOIN delivery_task t ON t.campaign_id=c.id
JOIN campaign_ai_draft d ON c.source_draft_id=d.id
WHERE c.id IN (7301,7302) GROUP BY c.id,d.id ORDER BY c.id;
"""


def seed(test):
    now = datetime.now(ZONE)
    today = now.replace(hour=0, minute=0, second=0, microsecond=0)
    monday = today - timedelta(days=7 + today.weekday())
    rows = query(
        test,
        "SET time_zone='+08:00'; START TRANSACTION;\n"
        + synthetic_rows(monday, today)
        + WINDOWS
        + REPORT
        + "COMMIT;",
    )
    users, audience = map(int, rows[0])
    campaigns = []
    for key, name, at, *counts in rows[1:]:
        estimate, tasks, sent, delivered, clicks, conversions, records = map(int, counts)
        campaigns.append(
            dict(
                id=int(key),
                name=name,
                at=at.replace(" ", "T") + "+08:00",
                estimated=estimate,
                tasks=tasks,
                sent=sent,
                delivered=delivered,
                clicks=clicks,
                conversions=conversions,
                records=records,
                deliveryRate=round(delivered / sent, 4),
                ctr=round(clicks / delivered, 4),
                conversionRate=round(conversions / clicks, 4),
            )
        )
    if (users, audience, len(campaigns)) != (12, 4, 2):
        raise SystemExit("Unexpected demo facts. Inspect the isolated DB and Shanghai date.")
    summary = dict(
        source="合成演示历史数据，非实际投放",
        generatedAt=now.isoformat(),
        users=users,
        audience=audience,
        fromInclusive=monday.isoformat(),
        toExclusive=(monday + timedelta(days=7)).isoformat(),
        campaigns=campaigns,
    )
    (directory(test) / "summary.json").write_text(
        json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8"
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--test", action="store_true")
    seed(parser.parse_args().test)
