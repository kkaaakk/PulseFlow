"""Mock Java here. Run real integration via scripts/workbuddy."""

import json
from collections.abc import Callable
from pathlib import Path
from secrets import token_hex
from typing import Any
from uuid import uuid4

import httpx
import pytest
from mcp.types import CallToolResult

from pulseflow_agent.clients.pulseflow_api import read_scope
from pulseflow_agent.mcp_server.models import REMINDER
from pulseflow_agent.mcp_server.server import WRITE, dispatch
from pulseflow_agent.security.pii_guardrail import PiiGuardrail

AUDIENCE = {
    "logic": "AND",
    "conditions": [
        {"field": "activeDays7d", "operator": "GTE", "value": 2, "valueType": "INTEGER"},
        {"field": "orderCount30d", "operator": "EQ", "value": 0, "valueType": "INTEGER"},
    ],
}
DSL = {
    "audience": AUDIENCE,
    "campaignName": "召回一期",
    "objective": "RETENTION",
    "channel": "IN_APP",
    "messageContent": REMINDER,
    "frequencyCap": {"maxTimes": 1, "windowHours": 24},
    "schedule": {
        "type": "ONCE",
        "timezone": "Asia/Shanghai",
        "sendAt": "2035-01-01T12:00:00+08:00",
    },
}
DRAFT = {"requestId": str(uuid4()), "dsl": DSL}
PRIVATE = "person@example.com"
BAD_DSL: list[dict[str, Any]] = [
    {"campaignName": "用户姓名"},
    {"campaignName": PRIVATE},
    {"campaignName": "13800138000"},
    {"channel": "EMAIL"},
    {"messageContent": "x" * 257},
    {"messageContent": "免费折扣"},
    {"promotionFacts": [{"type": "FREE"}]},
    {"audience": {"logic": "OR", "conditions": AUDIENCE["conditions"]}},
    {"audience": {"logic": "AND", "conditions": [{"field": "userId"}]}},
    {"warnings": []},
    {"frequencyCap": {"windowHours": 1, "maxTimes": 1}},
]
TIME = "2026-12-23T12:00:00+08:00"
SECRET = token_hex(32)


@pytest.fixture(autouse=True)
def configure(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    credential = tmp_path / "credential"
    credential.write_text(SECRET)
    monkeypatch.setenv("PULSEFLOW_MCP_TOKEN_FILE", str(credential))
    monkeypatch.setenv("PULSEFLOW_MCP_URL", "http://127.0.0.1:18001")


async def call(
    name: str,
    arguments: dict[str, Any],
    handler: Callable[[httpx.Request], httpx.Response],
) -> CallToolResult:
    token = read_scope.set(PRIVATE)
    try:
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as http:
            result = await dispatch(name, arguments, http, PiiGuardrail())
            assert SECRET not in str(result) and PRIVATE not in str(result)
            return result
    finally:
        read_scope.reset(token)


def blocked(_: httpx.Request) -> httpx.Response:
    pytest.fail("unsafe request reached Java")


@pytest.mark.parametrize(
    "invalid",
    [
        {**DRAFT, "operatorId": 1},
        {**DRAFT, "approvalStatus": "APPROVED"},
        {**DRAFT, "draftId": 9},
        {**DRAFT, "expectedRevision": 1},
        {**DRAFT, "estimatedAudienceCount": 1},
        {**DRAFT, "requestId": PRIVATE},
        {"requestId": str(uuid4())},
        *[{**DRAFT, "dsl": {**DSL, **bad}} for bad in BAD_DSL],
    ],
)
async def test_reject_before_write(invalid: dict[str, Any]) -> None:
    assert (await call(WRITE, invalid, blocked)).isError


@pytest.mark.parametrize("response", [401, 403, 409, 422, 500])
async def test_java_rejections_do_not_echo_details(response: int) -> None:
    result = await call(WRITE, DRAFT, lambda _: httpx.Response(response, json={"error": PRIVATE}))
    assert result.isError


async def test_unknown_write_recovered_by_request_and_replay(
    capsys: pytest.CaptureFixture[str],
) -> None:
    calls = []

    def java(req: httpx.Request) -> httpx.Response:
        assert req.headers["X-MCP-Token"] == SECRET
        assert (
            "X-PulseFlow-Agent-Token" not in req.headers
            and "X-PulseFlow-Read-Scope" not in req.headers
        )
        calls.append(req.url.path)
        if req.url.path.endswith("/status"):
            assert req.url.params["objectId"] == DRAFT["requestId"]
            return httpx.Response(
                200,
                json={
                    "name": DSL["campaignName"],
                    "draftId": 42,
                    "latest": True,
                    "draftStatus": "VALIDATED",
                    "rootId": 42,
                    "revision": 1,
                    "latestDraftId": 42,
                },
            )
        assert req.url.path.endswith("/drafts")
        assert json.loads(req.content)["requestId"] == DRAFT["requestId"]
        if len(calls) == 1:
            raise httpx.ReadTimeout(PRIVATE)
        return httpx.Response(
            200,
            json={
                "draftId": 42,
                "rootId": 42,
                "revision": 1,
                "draftStatus": "VALIDATED",
                "previewAt": TIME,
                "estimatedAudienceCount": 6,
                "idempotent": True,
            },
        )

    first = await call(WRITE, DRAFT, java)
    assert first.isError and "draft_result_unknown" in str(first) and len(calls) == 1
    query = {"objectType": "REQUEST", "objectId": DRAFT["requestId"]}
    state = await call("get_campaign", query, java)
    assert state.structuredContent and state.structuredContent["draftId"] == 42
    replay = await call(WRITE, DRAFT, java)
    assert replay.structuredContent and replay.structuredContent["idempotent"]
    assert "同一账号在上海自然日内跨活动最多一次" in replay.structuredContent["frequencySummary"]
    audit = capsys.readouterr().err
    assert all(value not in audit for value in (SECRET, PRIVATE, REMINDER, "campaignName"))
    assert json.loads(audit.splitlines()[-1])["idempotent"]


@pytest.mark.parametrize(
    "warning,count",
    [
        (None, 0),
        (None, 5),
        ("preview_unavailable", None),
        ("preview_truncated", None),
        ("profile_stale", None),
        ("validation_failed", None),
        ("profile_stale", 0),
    ],
)
async def test_preview_preserves_unknown(warning: str | None, count: int | None) -> None:
    def java(req: httpx.Request) -> httpx.Response:
        assert json.loads(req.content)["dsl"]["audience"] == AUDIENCE
        return httpx.Response(
            200,
            json={
                "metadata": {
                    "queryId": str(uuid4()),
                    "generatedAt": TIME,
                    "source": "audience-preview",
                    "warnings": [warning] if warning else [],
                    "dataVersion": "window-20261223-1200",
                },
                "validation": {
                    "valid": warning != "validation_failed",
                    "needsConfirmation": False,
                    "errors": [],
                    "missingFields": [],
                },
                "estimatedCount": count,
            },
        )

    result = await call("estimate_audience", {"audience": AUDIENCE}, java)
    if warning and count is not None:
        assert result.isError
    else:
        assert result.structuredContent and result.structuredContent["estimatedCount"] == count
        assert result.structuredContent["metadata"]["warnings"] == ([warning] if warning else [])


@pytest.mark.parametrize("name", ["春季", PRIVATE, "用户姓名", "13800138000", "收货地址", "住 址"])
async def test_check_candidate_names(name: str) -> None:
    payload = {
        "metadata": {
            "source": "campaign-lookup",
            "queryId": str(uuid4()),
            "generatedAt": TIME,
            "warnings": [],
            "dataVersion": None,
        },
        "candidates": [
            {"campaignId": i, "name": name, "channel": "IN_APP", "status": "CLOSED"} for i in [2, 3]
        ],
    }
    result = await call(
        "lookup_campaign", {"recent": True}, lambda _: httpx.Response(200, json=payload)
    )
    if name == "春季":
        assert result.structuredContent and result.structuredContent["match"] == "MULTIPLE"
    else:
        assert result.isError


async def test_local_endpoint_only(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("PULSEFLOW_MCP_URL", "http://127.0.0.1:80@example.org")
    result = await call("get_campaign", {"objectType": "DRAFT", "objectId": 2}, blocked)
    assert result.isError and "configuration_error" in str(result)


async def test_connection_failed_unknown_instead_of_zero() -> None:
    def unavailable(_: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError(PRIVATE)

    result = await call("estimate_audience", {"audience": AUDIENCE}, unavailable)
    assert result.isError and result.structuredContent is None


@pytest.mark.parametrize(
    ("window", "expected"),
    [
        (None, "尚无执行实例"),
        ("BEFORE_START", "尚未到计划执行时间"),
        ("IN_WINDOW", "仍在执行窗口内"),
        ("ELAPSED", "已超过执行窗口"),
    ],
)
async def test_approved_without_execution_and_empty_lookup(
    window: str | None, expected: str
) -> None:
    deadline = "2027-01-01T10:37:00+08:00" if window else None
    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path.endswith("/status"):
            return httpx.Response(
                200,
                json={
                    "campaignId": 7303,
                    "draftId": 7403,
                    "revision": 1,
                    "latest": True,
                    "name": "澄露护肤·会员召回第3期",
                    "campaignStatus": "ACTIVE",
                    "approvalStatus": "APPROVED",
                    "scheduledAt": "2027-01-01T10:00:00+08:00",
                    "executionDeadline": deadline,
                    "executionWindowState": window,
                    "executionId": None,
                    "executionStatus": None,
                },
            )
        assert request.url.path.endswith("/campaigns/lookup")
        return httpx.Response(
            200,
            json={
                "metadata": {
                    "source": "campaign-lookup",
                    "queryId": str(uuid4()),
                    "generatedAt": TIME,
                    "warnings": [],
                    "dataVersion": None,
                },
                "candidates": [],
            },
        )

    state = await call("get_campaign", {"objectType": "DRAFT", "objectId": 7403}, handler)
    assert state.structuredContent and "尚无执行实例" in state.structuredContent["nextStep"]
    assert expected in state.structuredContent["nextStep"]
    assert state.structuredContent["executionId"] is None
    assert state.structuredContent["campaignStatus"] == "ACTIVE"
    assert state.structuredContent["executionDeadline"] == deadline
    missing = await call("lookup_campaign", {"name": "不存在的场次"}, handler)
    assert missing.structuredContent and missing.structuredContent["match"] == "NO_MATCH"
