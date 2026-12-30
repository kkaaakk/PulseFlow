"""Real stdio client and Web round trip. Writes are confined to the test stack."""

import argparse
import asyncio
import json
from datetime import datetime, timedelta, timezone
from pathlib import Path
from uuid import uuid4

import httpx
from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client

ROOT = Path(__file__).resolve().parents[2]
SHANGHAI = timezone(timedelta(hours=8))
TOOLS = {
    "query_metrics",
    "compare_metrics",
    "breakdown_metrics",
    "estimate_audience",
    "lookup_campaign",
    "create_campaign_draft",
    "get_campaign",
    "review_campaign",
}


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def audience(days):
    return {
        "logic": "AND",
        "conditions": [
            {"field": "activeDays7d", "operator": "GTE", "value": days, "valueType": "INTEGER"},
            {"field": "orderCount30d", "operator": "EQ", "value": 0, "valueType": "INTEGER"},
        ],
    }


async def call(session, name, /, **args):
    result = await session.call_tool(name, args)
    if result.isError or result.structuredContent is None:
        raise RuntimeError(f"{name} failed. Check credentials, Java health and audit codes.")
    return result.structuredContent


async def check_reports(session, facts):
    tools = (await session.list_tools()).tools
    assert len(tools) == len(TOOLS) and {t.name for t in tools} == TOOLS
    assert all(t.inputSchema and t.outputSchema for t in tools)
    period = {k: facts[k] for k in ("fromInclusive", "toExclusive")}
    first, second = facts["campaigns"]
    filters = [
        {
            "field": "CAMPAIGN_ID",
            "operator": "IN",
            "values": [str(c["id"]) for c in facts["campaigns"]],
        }
    ]
    for metric, key in [
        ("SENT", "sent"),
        ("DELIVERED", "delivered"),
        ("CLICKS", "clicks"),
        ("CONVERSIONS", "conversions"),
        ("ATTRIBUTED_CONVERSIONS", "records"),
    ]:
        data = await call(
            session, "query_metrics", metric=metric, timeRange=period, filters=filters
        )
        assert float(data["rows"][0]["value"]) == first[key] + second[key], metric
        assert data["metadata"]["queryId"]
    # Two equal three-day periods include the Tuesday and Friday fixtures respectively.
    start = datetime.fromisoformat(period["fromInclusive"])
    split = (start + timedelta(days=3)).isoformat()
    compare = await call(
        session,
        "compare_metrics",
        metric="CTR",
        filters=filters,
        baselinePeriod={**period, "toExclusive": split},
        currentPeriod={
            "fromInclusive": split,
            "toExclusive": (start + timedelta(days=6)).isoformat(),
        },
    )
    row = compare["rows"][0]
    assert float(row["baseline"]) == first["ctr"] and float(row["current"]) == second["ctr"]
    assert float(row["absoluteDelta"]) == 0.1 and float(row["relativeDelta"]) == 0.2
    groups = await call(
        session,
        "breakdown_metrics",
        dimension="DAY",
        metric="CLICKS",
        filters=filters,
        timeRange=period,
    )
    assert [float(r["value"]) for r in groups["rows"]] == [first["clicks"], second["clicks"]]
    for days, expected in [(2, facts["audience"]), (6, 0)]:
        preview = await call(session, "estimate_audience", audience=audience(days))
        assert preview["estimatedCount"] == expected and preview["validation"]["valid"]
    missing = await call(session, "lookup_campaign", name="合成验证不存在的场次")
    assert missing["match"] == "NO_MATCH"
    for campaign in facts["campaigns"]:
        found = await call(session, "lookup_campaign", name=campaign["name"])
        assert found["match"] == "UNIQUE" and found["candidates"][0]["campaignId"] == campaign["id"]
        status = await call(session, "get_campaign", objectType="CAMPAIGN", objectId=campaign["id"])
        assert status["campaignStatus"] == "CLOSED"
        report = await call(session, "review_campaign", campaignId=campaign["id"], timeRange=period)
        for key, field in {
            "estimated": "estimatedAudienceCount",
            "tasks": "taskCount",
            "sent": "sentCount",
            "delivered": "deliveredCount",
            "clicks": "clickedCount",
            "conversions": "convertedCount",
            "records": "attributedConversions",
            "deliveryRate": "deliveryRate",
            "ctr": "clickRate",
            "conversionRate": "conversionRate",
        }.items():
            assert float(report[field]) == campaign[key], field
        assert report["maturity"] == "PROVISIONAL" and report["executionStatus"] == "DONE"
        assert report["previewAt"] and status["executionId"]
        assert (
            sum(r["attributionCount"] for r in report["attribution"]["rows"]) == campaign["records"]
        )
    print("PASS initialize, 8 tools, 7 read tools vs SQL, including 0 audience and attribution")


def login(http, account):
    response = http.post(
        "/api/auth/login", json={"operatorId": account["id"], "password": account["password"]}
    )
    # Keep Web sessions separate. Otherwise the last login can authenticate
    # requests intended to carry only an external client credential.
    http.cookies.clear()
    return {"token": response.raise_for_status().json()["data"]["tokenValue"]}


def counts():
    from seed import query

    return query(
        True,
        "SELECT (SELECT COUNT(*) FROM campaign_ai_draft), "
        "(SELECT COUNT(*) FROM campaign), (SELECT COUNT(*) FROM delivery_task), "
        "(SELECT COUNT(*) FROM campaign_execution)",
    )


def negative_checks(http, directory, payload):
    route = "/external/v1/mcp"

    def token(name):
        return {"X-MCP-Token": (directory / (name + ".token")).read_text().strip()}

    auth = token("mcp")
    before = counts()
    for headers in [{}, {"X-MCP-Token": uuid4().hex}, token("revoked")]:
        assert http.post(route + "/drafts", headers=headers, json=payload).status_code == 401
    readonly = token("readonly")
    assert http.get(route + "/campaigns/lookup?recent=true", headers=readonly).status_code == 200
    assert http.post(route + "/drafts", headers=readonly, json=payload).status_code == 403
    for extra in [{"operatorId": 1}, {"approvalStatus": "APPROVED"}, {"estimatedAudienceCount": 9}]:
        assert http.post(route + "/drafts", headers=auth, json=payload | extra).status_code == 400
    for override in [
        {"channel": "EMAIL"},
        {"messageContent": "X" * 300},
        {"messageContent": "未经批准的折扣"},
        {"campaignName": ""},
        {"audience": audience(6)},
    ]:
        invalid = payload | {"dsl": payload["dsl"] | override}
        assert http.post(route + "/drafts", headers=auth, json=invalid).status_code in (
            400,
            409,
            422,
        )
    assert http.get(
        "/internal/v1/agent-tools/campaigns/lookup?recent=true", headers=auth
    ).status_code in (401, 503)
    assert counts() == before
    return auth, token("other")


async def check_write(session, directory, facts, http):
    accounts = read(directory / "accounts.json")
    operator, admin = [login(http, accounts[k]) for k in ("operator", "admin")]
    when = (datetime.now(SHANGHAI) + timedelta(days=1)).replace(microsecond=0)
    dsl = {
        "schemaVersion": 1,
        "campaignName": "自动化召回" + uuid4().hex[:6],
        "objective": "RETENTION",
        "audience": audience(2),
        "channel": "IN_APP",
        "schedule": {"type": "ONCE", "sendAt": when.isoformat(), "timezone": "Asia/Shanghai"},
        "frequencyCap": {"maxTimes": 1, "windowHours": 24},
        "promotionFacts": [],
        "messageContent": "欢迎回到澄露护肤，探索适合你的日常护理方案。",
    }
    payload = {"requestId": str(uuid4()), "dsl": dsl}
    auth, other = negative_checks(http, directory, payload)
    original = counts()[0]
    tool = "create_campaign_draft"
    receipt = await call(session, tool, **payload)
    draft = receipt["draftId"]
    assert not receipt["idempotent"] and not receipt.get("campaignId")
    assert receipt["estimatedAudienceCount"] == facts["audience"] and receipt["revision"] == 1
    replay = await call(session, tool, **payload)
    assert replay["idempotent"] and replay["draftId"] == draft
    changed = dsl | {
        "schedule": dsl["schedule"] | {"sendAt": (when + timedelta(hours=1)).isoformat()}
    }
    assert (await session.call_tool(tool, payload | {"dsl": changed})).isError
    status = await call(
        session, "get_campaign", objectType="REQUEST", objectId=payload["requestId"]
    )
    assert status["draftId"] == draft and status["latest"]
    base = "/external/v1/mcp"
    assert http.get(
        base + "/status", params={"objectType": "DRAFT", "objectId": draft}, headers=other
    ).status_code in (403, 404)
    edit = {"requestId": str(uuid4()), "draftId": draft, "expectedRevision": 1, "dsl": changed}
    revised = await call(session, tool, **edit)
    current = revised["draftId"]
    assert current != draft and revised["revision"] == 2 and revised["rootId"] == receipt["rootId"]
    assert (await call(session, tool, **edit))["idempotent"]
    old = await call(session, "get_campaign", objectType="DRAFT", objectId=draft)
    assert not old["latest"] and old["latestDraftId"] == current
    drafts = "/api/campaign-drafts"
    assert http.post(f"{drafts}/{draft}/confirm", headers=operator).status_code == 409
    record = http.get(f"{drafts}/{current}", headers=operator).raise_for_status().json()["data"]
    assert (
        record["own"] and record["current"] and record["dsl"]["campaignName"] == dsl["campaignName"]
    )
    confirm = f"{drafts}/{current}/confirm"
    assert http.post(confirm, headers=auth).status_code in (401, 403)
    campaign = http.post(confirm, headers=operator).raise_for_status().json()["data"]["campaignId"]
    pending = await call(session, "get_campaign", objectType="DRAFT", objectId=current)
    assert pending["approvalStatus"] == "PENDING" and pending["campaignId"] == campaign
    decision = f"/api/campaigns/{campaign}/decision"
    approve = {"revision": 2, "approve": True}
    for headers in [auth, operator, auth | admin]:
        denied = http.post(decision, headers=headers, json=approve)
        assert denied.status_code in (401, 403), denied.status_code
    assert http.post(decision, headers=admin, json=approve | {"revision": 1}).status_code == 409
    assert http.get(f"{base}/campaigns/{campaign}/performance", headers=other).status_code in (
        403,
        404,
    )
    http.post(decision, headers=admin, json=approve).raise_for_status()
    forbidden = edit | {"requestId": str(uuid4()), "draftId": current, "expectedRevision": 2}
    assert (await session.call_tool(tool, forbidden)).isError
    active = await call(session, "get_campaign", objectType="CAMPAIGN", objectId=campaign)
    assert active["approvalStatus"] == "APPROVED" and active["campaignStatus"] == "ACTIVE"
    report = await call(session, "review_campaign", campaignId=campaign)
    assert report["taskCount"] == 0
    assert list(map(int, counts()[0])) == [
        int(original[0]) + 2,
        int(original[1]) + 1,
        int(original[2]),
        int(original[3]),
    ]
    print("PASS credential and object isolation, replay, conflict, revision, approval, no delivery")
    return current


async def run(test, full):
    directory = ROOT / "runtime" / ("workbuddy-test" if test else "workbuddy-demo")
    config = read(directory / "mcp.json")["mcpServers"]["pulseflow"]
    params = StdioServerParameters(**config, cwd=directory)
    facts = read(directory / "summary.json")
    async with stdio_client(params) as streams, ClientSession(*streams) as session:
        await session.initialize()
        await check_reports(session, facts)
        if full:
            assert test and config["env"]["PULSEFLOW_MCP_URL"] == "http://127.0.0.1:18403"
            with httpx.Client(base_url="http://127.0.0.1:18403", trust_env=False) as http:
                current = await check_write(session, directory, facts, http)
    if full:
        async with stdio_client(params) as streams, ClientSession(*streams) as session:
            await session.initialize()
            item = await call(session, "get_campaign", objectType="DRAFT", objectId=current)
            assert item["approvalStatus"] == "APPROVED"
            print("PASS persisted approval after client restart", current)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--test", action="store_true")
    parser.add_argument("--full", action="store_true")
    args = parser.parse_args()
    if not __debug__ or (args.full and not args.test):
        parser.error("Assertions must be enabled. --full requires --test.")
    asyncio.run(asyncio.wait_for(run(args.test, args.full), timeout=120))
