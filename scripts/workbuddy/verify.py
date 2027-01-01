"""Real stdio client and Web round trip. Writes are confined to the test stack."""

import argparse
import asyncio
import json
from datetime import datetime, timedelta, timezone
from pathlib import Path
from tempfile import TemporaryDirectory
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
            {
                "field": "activeDays7d",
                "operator": "GTE",
                "value": days,
                "valueType": "INTEGER",
            },
            {
                "field": "orderCount30d",
                "operator": "EQ",
                "value": 0,
                "valueType": "INTEGER",
            },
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
        assert float(data["rows"][0]["value"]) == facts["weekly"][key], metric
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
    assert [float(r["value"]) for r in groups["rows"]] == [
        first["clicks"],
        second["clicks"],
    ]
    for days, expected in [(2, facts["audience"]), (3, 3), (6, 0)]:
        preview = await call(session, "estimate_audience", audience=audience(days))
        assert preview["estimatedCount"] == expected and preview["validation"]["valid"]
    missing = await call(session, "lookup_campaign", name="合成验证不存在的场次")
    assert missing["match"] == "NO_MATCH"
    for campaign in facts["campaigns"]:
        found = await call(session, "lookup_campaign", name=campaign["name"])
        assert found["match"] == "UNIQUE" and found["candidates"][0]["campaignId"] == campaign["id"]
        status = await call(session, "get_campaign", objectType="CAMPAIGN", objectId=campaign["id"])
        assert status["campaignStatus"] == "CLOSED"
        assert status["executionDeadline"] == found["candidates"][0]["executionDeadline"]
        assert status["executionDeadline"] and status["executionWindowState"] is None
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
        "/api/auth/login",
        json={"operatorId": account["id"], "password": account["password"]},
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


CLIENTS = "/api/system/mcp-clients"
BASE = "/external/v1/mcp"
READ = ["metrics:read", "audience:estimate", "campaign:read"]
WRITE = "draft:write"


def success(response):
    data = response.raise_for_status().json()
    assert data["code"] == 200
    return data["data"]


def negative_checks(http, auth, payload):
    route = BASE
    before = counts()
    for headers in [{}, {"X-MCP-Token": uuid4().hex * 2}]:
        assert http.post(route + "/drafts", headers=headers, json=payload).status_code == 401
    for extra in [
        {"operatorId": 1},
        {"approvalStatus": "APPROVED"},
        {"estimatedAudienceCount": 9},
    ]:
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


def settings(name):
    return {
        "clientName": name,
        "operatorId": 1024,
        "scopes": READ,
        "enabled": True,
        "expiresAt": None,
    }


class TestGrant:
    """Only ever touch a disposable client, never the local WorkBuddy grant."""

    def __init__(self, http, admin, path):
        self.http, self.admin, self.path = http, admin, path
        self.plan = settings(
            "联调" + uuid4().hex.translate(str.maketrans("0123456789", "ghijklmnop"))[:14]
        )
        issued = success(http.post(CLIENTS, headers=admin, json=self.plan))
        self.client = issued["client"]
        self.url = f"{CLIENTS}/{self.client['id']}"
        self.token = issued["token"]
        self.path.write_text(self.token, encoding="ascii")

    def change(self, **updates):
        plan = self.plan | updates
        body = plan | {"version": self.client["version"]}
        self.client = success(self.http.put(self.url, headers=self.admin, json=body))
        self.plan = plan
        assert "token" not in self.client and set(self.client["scopes"]) == set(plan["scopes"])

    def rotate(self):
        issued = success(
            self.http.post(
                self.url + "/rotate",
                headers=self.admin,
                json={"version": self.client["version"]},
            )
        )
        assert self.token != issued["token"]
        self.client = issued["client"]
        self.token = issued["token"]


async def denied(session, name, params, error="forbidden"):
    result = await session.call_tool(name, params)
    assert result.isError and error in str(result), name


async def check_write(session, directory, facts, http, grant, admin):
    operator = login(http, read(directory / "accounts.json")["operator"])
    when = (datetime.now(SHANGHAI) + timedelta(days=1)).replace(microsecond=0)
    dsl = {
        "schemaVersion": 1,
        "campaignName": "自动化召回" + uuid4().hex[:6],
        "objective": "RETENTION",
        "audience": audience(2),
        "channel": "IN_APP",
        "schedule": {
            "type": "ONCE",
            "sendAt": when.isoformat(),
            "timezone": "Asia/Shanghai",
        },
        "frequencyCap": {"maxTimes": 1, "windowHours": 24},
        "promotionFacts": [],
        "messageContent": "欢迎回到澄露护肤，探索适合你的日常护理方案。",
    }
    payload = {"requestId": str(uuid4()), "dsl": dsl}
    original = counts()[0]
    tool = "create_campaign_draft"
    selector = {"recent": True}
    saved = grant.client["version"]
    assert http.get(CLIENTS, headers=operator).status_code == 403
    assert (
        http.put(grant.url, headers=operator, json=grant.plan | {"version": saved}).status_code
        == 403
    )
    assert (
        http.post(CLIENTS, headers=admin, json=grant.plan | {"scopes": ["approve"]}).status_code
        == 400
    )
    assert http.post(CLIENTS, headers=admin, json=grant.plan | {"operatorId": 1}).status_code == 400
    await denied(session, tool, payload)
    await denied(
        session,
        "get_campaign",
        {"objectType": "REQUEST", "objectId": payload["requestId"]},
        "not_found",
    )
    grant.change(enabled=False)
    await denied(session, "lookup_campaign", selector, "unauthorized")
    grant.change(enabled=True, expiresAt=(when - timedelta(days=2)).isoformat())
    await denied(session, "lookup_campaign", selector, "unauthorized")
    grant.change(expiresAt=None, scopes=["campaign:read"])
    await denied(session, "estimate_audience", {"audience": audience(2)})
    await denied(
        session,
        "query_metrics",
        {
            "metric": "SENT",
            "timeRange": {k: facts[k] for k in ("fromInclusive", "toExclusive")},
        },
    )
    await call(session, "lookup_campaign", **selector)
    grant.rotate()
    await denied(session, "lookup_campaign", selector, "unauthorized")
    grant.path.write_text(grant.token, encoding="ascii")
    await call(session, "lookup_campaign", **selector)
    auth = {"X-MCP-Token": grant.token}
    assert http.get(CLIENTS, headers=auth | admin).status_code == 403
    listing = http.get(CLIENTS, headers=admin)
    assert "token" not in listing.text.lower() and grant.token not in listing.text
    grant.change(scopes=[WRITE])
    await denied(session, "lookup_campaign", selector)
    assert counts()[0] == original
    negative_checks(http, auth, payload)
    receipt = await call(session, tool, **payload)
    draft = receipt["draftId"]
    assert not receipt["idempotent"] and not receipt.get("campaignId")
    assert "同一账号在上海自然日内跨活动最多一次" in receipt["frequencySummary"]
    assert receipt["estimatedAudienceCount"] == facts["audience"] and receipt["revision"] == 1
    grant.change(scopes=READ)
    await denied(session, tool, payload)
    await denied(session, tool, payload | {"requestId": str(uuid4())})
    grant.change(scopes=READ + [WRITE])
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
    # Same operator, distinct client. A request reference is private to its issuing client.
    peer = {"X-MCP-Token": (directory / "mcp.token").read_text().strip()}
    assert (
        http.get(
            BASE + "/status",
            params={"objectType": "REQUEST", "objectId": payload["requestId"]},
            headers=peer,
        ).status_code
        == 404
    )
    edit = {
        "requestId": str(uuid4()),
        "draftId": draft,
        "expectedRevision": 1,
        "dsl": changed,
    }
    await denied(session, tool, edit | {"expectedRevision": 2}, "draft_conflict")
    revised = await call(session, tool, **edit)
    current = revised["draftId"]
    assert current != draft and revised["revision"] == 2 and revised["rootId"] == receipt["rootId"]
    assert revised["frequencySummary"] == receipt["frequencySummary"]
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
        refused = http.post(decision, headers=headers, json=approve)
        assert refused.status_code in (401, 403), refused.status_code
    assert http.post(decision, headers=admin, json=approve | {"revision": 1}).status_code == 409
    http.post(decision, headers=admin, json=approve).raise_for_status()
    forbidden = edit | {
        "requestId": str(uuid4()),
        "draftId": current,
        "expectedRevision": 2,
    }
    assert (await session.call_tool(tool, forbidden)).isError
    active = await call(session, "get_campaign", objectType="CAMPAIGN", objectId=campaign)
    assert active["approvalStatus"] == "APPROVED" and active["campaignStatus"] == "ACTIVE"
    assert active["executionWindowState"] == "BEFORE_START" and active["executionId"] is None
    detail = http.get(f"/api/campaigns/{campaign}", headers=operator).raise_for_status().json()["data"]
    end = datetime.fromisoformat(detail["campaign"]["endTime"])
    assert datetime.fromisoformat(active["executionDeadline"]).replace(tzinfo=None) == end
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
    if not full:
        return
    assert test and config["env"]["PULSEFLOW_MCP_URL"] == "http://127.0.0.1:18403"
    with (
        httpx.Client(base_url="http://127.0.0.1:18403", trust_env=False) as http,
        TemporaryDirectory(dir=directory) as tmp,
    ):
        admin = login(http, read(directory / "accounts.json")["admin"])
        grant = TestGrant(http, admin, Path(tmp) / "client.token")
        try:
            config["env"]["PULSEFLOW_MCP_TOKEN_FILE"] = str(grant.path)
            params = StdioServerParameters(**config, cwd=tmp)
            async with (
                stdio_client(params) as streams,
                ClientSession(*streams) as session,
            ):
                await session.initialize()
                current = await check_write(session, directory, facts, http, grant, admin)
            async with (
                stdio_client(params) as streams,
                ClientSession(*streams) as session,
            ):
                await session.initialize()
                item = await call(session, "get_campaign", objectType="DRAFT", objectId=current)
                assert item["approvalStatus"] == "APPROVED"
                print(
                    "PASS dynamic scopes, rotation, persisted approval after client restart",
                    current,
                )
        finally:
            grant.change(enabled=False, scopes=[])


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--test", action="store_true")
    parser.add_argument("--full", action="store_true")
    args = parser.parse_args()
    if not __debug__ or (args.full and not args.test):
        parser.error("Assertions must be enabled. --full requires --test.")
    asyncio.run(asyncio.wait_for(run(args.test, args.full), timeout=120))
