"""Phase 02 contracts, SOP loading and campaign lookup coverage."""

import asyncio
from typing import Any
from uuid import uuid4

import httpx
import pytest
from pydantic import SecretStr, ValidationError
from pydantic_ai import ModelMessage, ModelRequest, ModelResponse, ToolCallPart, ToolReturnPart
from pydantic_ai.models.function import AgentInfo, FunctionModel

from pulseflow_agent.agent.growth_investigator import GrowthInvestigator
from pulseflow_agent.agent.instructions import GROWTH_INVESTIGATOR_INSTRUCTIONS, SOP_DIGEST
from pulseflow_agent.clients.pulseflow_api import (
    READ_SCOPE_HEADER,
    PulseFlowApiClient,
    ToolClientError,
    read_scope,
)
from pulseflow_agent.config import AgentSettings
from pulseflow_agent.domain.campaign_proposal import CampaignProposal, StoredCampaignProposal
from pulseflow_agent.domain.contracts import (
    CampaignLookupResponse,
    ToolMetadata,
    UnsafeToolValueError,
)
from pulseflow_agent.domain.investigation import ToolObservation
from pulseflow_agent.security.pii_guardrail import AzurePiiGuardrail
from pulseflow_agent.sop import (
    SOP_VERSION,
    declared_sop_version,
    load_marketing_sop,
    sop_digest,
)


def config() -> AgentSettings:
    return AgentSettings.model_validate({
        "pulseflow_java_base_url": "http://java.internal:8080",
        "pulseflow_agent_internal_token": SecretStr("test-internal-token"),
        "pulseflow_agent_database_url": SecretStr("sqlite+aiosqlite:///:memory:"),
    })


def metadata(data_version: str | None) -> dict[str, object]:
    return {
        "queryId": str(uuid4()),
        "generatedAt": "2026-12-29T00:00:00Z",
        "dataVersion": data_version,
        "source": "audience-preview",
        "warnings": [],
    }


@pytest.mark.parametrize(
    "value",
    [
        "window-20261229-0800",
        "window-20240229-2359",
        "profile-v1",
        "profile-v12",
        "profile-20261229-0800",
    ],
)
def test_real_java_version_formats_are_accepted(value: str) -> None:
    parsed = ToolMetadata.model_validate(metadata(value))
    assert parsed.data_version == value


@pytest.mark.parametrize(
    "value",
    [
        "window-20261301-0800",
        "window-20261229-2460",
        "window-2026122-0800",
        "profile-v1-extra",
        "window-" + "9" * 70,
        "campaign-summary:not-a-time",
        "window-20261229-0800 ",
    ],
)
def test_malformed_versions_are_rejected(value: str) -> None:
    with pytest.raises((ValidationError, UnsafeToolValueError)):
        ToolMetadata.model_validate(metadata(value))


def test_preview_response_distinguishes_zero_from_failure_and_truncation() -> None:
    zero = {
        "metadata": metadata("window-20261229-0800"),
        "estimatedCount": 0,
        "validation": {
            "valid": True,
            "needsConfirmation": False,
            "errors": [],
            "missingFields": [],
        },
    }
    from pulseflow_agent.domain.contracts import AudienceResponse

    assert AudienceResponse.model_validate(zero).estimated_count == 0
    failed = {**zero, "estimatedCount": None,
              "metadata": {**metadata("window-20261229-0800"), "warnings": ["preview_unavailable"]}}
    assert AudienceResponse.model_validate(failed).estimated_count is None
    truncated = {**zero, "estimatedCount": None,
                 "metadata": {**metadata(None), "warnings": ["preview_truncated"]}}
    assert AudienceResponse.model_validate(truncated).estimated_count is None
    with pytest.raises(ValidationError):
        AudienceResponse.model_validate({
            **zero,
            "metadata": {**metadata("window-20261229-0800"), "warnings": ["preview_truncated"]},
        })
    with pytest.raises(ValidationError):
        AudienceResponse.model_validate({**zero, "estimatedCount": 50001})


def test_unified_sop_is_loaded_into_agent_instructions() -> None:
    sop = load_marketing_sop()
    for marker in ("marketing-analysis", "campaign-planning", "campaign-review"):
        assert marker in sop
    for rule in ("activeDays7d", "orderCount30d", "IN_APP", "百分点", "Last-Touch"):
        assert rule in sop
    assert declared_sop_version() == SOP_VERSION
    assert len(SOP_DIGEST) == 12 and SOP_DIGEST == sop_digest()
    assert sop in GROWTH_INVESTIGATOR_INSTRUCTIONS
    assert "You are PulseFlow's Growth Investigation Agent" in GROWTH_INVESTIGATOR_INSTRUCTIONS


def test_recall_audience_rejects_unsupported_paid_order_condition() -> None:
    with pytest.raises(ValidationError):
        CampaignProposal.model_validate({
            "campaign_name": "召回",
            "objective": "RETENTION",
            "rationale": "r",
            "target_audience": {"logic": "AND", "conditions": [
                {"field": "orderCount30d", "operator": "EQ", "value": 1, "value_type": "INTEGER"}
            ]},
            "message_content": "澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。",
            "channel": "IN_APP",
            "schedule": {"type": "ONCE", "send_at": "2027-01-01T10:00:00+08:00",
                         "timezone": "Asia/Shanghai"},
            "frequency_cap": {"max_times": 1, "window_hours": 24},
            "supporting_evidence_ids": [str(uuid4())],
        })


def test_proposal_maps_message_content_into_dsl() -> None:
    evidence_id = str(uuid4())
    proposal = CampaignProposal.model_validate({
        "campaign_name": "澄露护肤定时召回",
        "objective": "RETENTION",
        "rationale": "近期活跃未支付用户召回",
        "target_audience": {"logic": "AND", "conditions": [
            {"field": "activeDays7d", "operator": "GTE", "value": 2, "value_type": "INTEGER"},
            {"field": "orderCount30d", "operator": "EQ", "value": 0, "value_type": "INTEGER"},
        ]},
        "message_content": "澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。",
        "channel": "IN_APP",
        "schedule": {"type": "ONCE", "send_at": "2027-01-01T10:00:00+08:00",
                     "timezone": "Asia/Shanghai"},
        "frequency_cap": {"max_times": 1, "window_hours": 24},
        "supporting_evidence_ids": [evidence_id],
    })
    dsl = proposal.to_dsl()
    assert dsl.message_content == "澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。"
    assert dsl.audience.conditions[1].value == 0
    assert proposal.promotion_facts == []
    legacy = proposal.model_dump()
    legacy["target_audience"]["logic"] = "OR"
    historical = StoredCampaignProposal.model_validate(legacy)
    assert historical.target_audience.logic == "OR"
    with pytest.raises(ValidationError):
        historical.to_dsl()
    with pytest.raises(ValidationError):
        CampaignProposal.model_validate(legacy)


async def test_lookup_and_review_tools_expose_bounded_candidates_and_fields() -> None:
    cfg = config()
    paths: list[str] = []
    candidates = {
        "metadata": {**metadata(None), "source": "campaign-lookup", "queryId": str(uuid4())},
        "candidates": [{
            "campaignId": 123, "draftId": 456, "name": "澄露护肤定时召回",
            "channel": "IN_APP", "scheduledAt": "2026-12-30T10:00:00+08:00",
            "status": "ACTIVE", "approvalStatus": "APPROVED", "revision": 2,
            "executionStatus": "DONE",
        }],
    }
    performance = {
        "metadata": {**metadata("campaign-summary:2026-12-29T00:00:00Z"),
                     "source": "campaign-summary", "queryId": str(uuid4())},
        "campaignId": 123, "available": True, "targetAudienceCount": 80,
        "sentCount": 70, "deliveredCount": 60, "clickedCount": 12, "convertedCount": 3,
        "deliveryRate": "0.8571", "clickRate": "0.2000", "conversionRate": "0.2500",
        "calculatedAt": "2026-12-29T00:00:00Z",
        "estimatedAudienceCount": 100, "previewAt": "2026-12-28T10:00:00+08:00",
        "executionStatus": "DONE", "approvalStatus": "APPROVED",
        "attributedConversions": 4, "taskCount": 80, "status": "ACTIVE",
        "maturity": "PROVISIONAL",
    }

    def java(request: httpx.Request) -> httpx.Response:
        paths.append(request.url.path)
        if request.url.path.endswith("/campaigns/lookup"):
            assert request.method == "GET"
            assert request.url.params.get("name") == "澄露护肤定时召回"
            return httpx.Response(200, json=candidates)
        if request.url.path.endswith("/campaigns/123/performance"):
            return httpx.Response(200, json=performance)
        raise AssertionError("Unexpected Java path")

    def model(messages: list[ModelMessage], info: AgentInfo) -> ModelResponse:
        results = [
            ToolObservation.model_validate_json(part.content)
            if isinstance(part.content, str)
            else ToolObservation.model_validate(part.content)
            for message in messages
            for part in message.parts
            if isinstance(part, ToolReturnPart)
        ]
        if len(results) == 0:
            request = next(message for message in messages if isinstance(message, ModelRequest))
            assert request.instructions is not None
            clock_line = next(
                line for line in request.instructions.splitlines()
                if line.startswith("Current business time (Asia/Shanghai): ")
            )
            assert clock_line.endswith("+08:00")
            return ModelResponse(parts=[ToolCallPart("lookup_campaign", {"request": {
                "name": "澄露护肤定时召回"}})])
        if len(results) == 1:
            assert "candidates=1" in results[0].observation
            assert "executionStatus=DONE" in results[0].observation
            return ModelResponse(parts=[ToolCallPart("get_campaign_performance", {
                "campaign_id": 123})])
        assert "estimatedAudience=100" in results[1].observation
        assert "maturity=PROVISIONAL" in results[1].observation
        assert "attributedRecords=4" in results[1].observation
        ids = [item.evidence_id for item in results]
        diagnosis: dict[str, Any] = {
            "status": "DIAGNOSED", "summary": "活动丙指标可核查",
            "findings": [{"claim": "归因转化人数 3，归因记录 4", "evidence_ids": ids}],
            "evidence_ids": ids, "unresolved_questions": [], "confidence": "medium",
            "recommended_next_action": None,
        }
        name = info.output_tools[0].name
        return ModelResponse(parts=[ToolCallPart(name, diagnosis)])

    async with httpx.AsyncClient(transport=httpx.MockTransport(java)) as http:
        result = await GrowthInvestigator(
            cfg, AzurePiiGuardrail(cfg, http), PulseFlowApiClient(cfg, http),
            model=FunctionModel(model),
        ).run("刚才那次召回活动表现怎么样？")

    assert result.tool_trajectory == ["lookup_campaign", "get_campaign_performance"]
    assert result.evidence[0].query == {"exactNameLookup": True}
    assert "澄露护肤定时召回" not in str(result.evidence[0].query)
    assert paths == [
        "/internal/v1/agent-tools/campaigns/lookup",
        "/internal/v1/agent-tools/campaigns/123/performance",
    ]


async def test_read_scope_is_forwarded_only_from_context_and_auth_errors_are_stable() -> None:
    cfg = config()
    seen: list[str | None] = []

    def java(request: httpx.Request) -> httpx.Response:
        seen.append(request.headers.get(READ_SCOPE_HEADER))
        return httpx.Response(403, json={"error": "forbidden", "detail": "secret"})

    async with httpx.AsyncClient(transport=httpx.MockTransport(java)) as http:
        client = PulseFlowApiClient(cfg, http)
        with pytest.raises(ToolClientError) as error:
            await client.get_campaign_performance(5)
        assert error.value.code == "java_tool_unauthorized"
        token = read_scope.set("0b0f7a54-4d5e-4a53-9f80-2b0f36a6c111")
        try:
            with pytest.raises(ToolClientError):
                await client.get_campaign_performance(5)
        finally:
            read_scope.reset(token)
    assert seen == [None, "0b0f7a54-4d5e-4a53-9f80-2b0f36a6c111"]


def test_lookup_response_rejects_unsupported_channel() -> None:
    with pytest.raises(ValidationError):
        CampaignLookupResponse.model_validate({
            "metadata": {**metadata(None), "source": "campaign-lookup", "queryId": str(uuid4())},
            "candidates": [{
                "campaignId": 1, "draftId": 2, "name": "x", "channel": "SMS",
                "scheduledAt": None, "status": "ACTIVE", "approvalStatus": None,
                "revision": None, "executionStatus": None,
            }],
        })


def test_lookup_args_reject_multiple_selectors() -> None:
    from pulseflow_agent.domain.contracts import CampaignLookupArgs

    with pytest.raises(ValidationError):
        CampaignLookupArgs.model_validate({"campaignId": 1, "recent": True})
    with pytest.raises(ValidationError):
        CampaignLookupArgs.model_validate({"name": "  "})


async def test_read_scope_context_is_isolated_between_concurrent_tasks() -> None:
    async def worker(value: str, delay: float) -> str | None:
        token = read_scope.set(value)
        try:
            await asyncio.sleep(delay)
            return read_scope.get()
        finally:
            read_scope.reset(token)

    results = list(await asyncio.gather(worker("scope-a", 0.03), worker("scope-b", 0.01)))
    assert results == ["scope-a", "scope-b"]
    assert read_scope.get() is None
