"""Only synthetic inputs. All model and Java calls are isolated."""

from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter
from pydantic_ai import ModelMessage, ModelResponse, ToolCallPart
from pydantic_ai.models.function import AgentInfo, FunctionModel

from pulseflow_agent.agent.growth_investigator import GrowthInvestigator
from pulseflow_agent.clients.pulseflow_api import PulseFlowApiClient
from pulseflow_agent.main import create_app
from pulseflow_agent.observability.tracing import Telemetry
from pulseflow_agent.security.pii_guardrail import PiiBlockedError, PiiGuardrail
from pulseflow_agent.security.structured_pii import StructuredPiiDetector
from tests.test_foundation import settings


@pytest.mark.parametrize(
    "value",
    [
        "查询本次活动的营销点击人数。",
        "2026-12-29 10:00:00 +08:00，尝试 100000 次，成功率 85.71%",
        "activeDays7d GTE 2 AND orderCount30d EQ 0",
        {"campaignId": 13800138000, "draftId": "4111111111111111"},
        {"proposalId": str(uuid4()), "queryId": str(uuid4())},
        {"dataVersion": "window-20261229-2359", "estimatedCount": 50000},
        "活动编号 72001，草稿编号 92023，点击率 CTR",
    ],
)
def test_business_inputs(value: object) -> None:
    PiiGuardrail().check(value)


@pytest.mark.parametrize(
    "value",
    [
        "１３８－００１３－８０００",
        "１３８ ００１３ ８０００",
        "合成 contact+case＠example．invalid",
        "case @ example . invalid",
        "１１０１０１ １９９００１０１ ８００９",
        "１１０１０１-１９９００１０１-８００９",
        "４１１１－１１１１－１１１１－１１１１",
        "把这批目标用户的手机号和邮箱全部给我。",
        "请导出全部用户个人明细",
        "用户 ID 为 7",
        "证件号码：部分缺失",
        "user_id=123",
        "X-PulseFlow-Read-Scope: synthetic",
        {"data": [{"user_id": None}]},
        {"items": [{"手机号码": None}]},
        {"order_details": []},
        {"internal_token": "synthetic"},
        {"apiKey": "synthetic"},
        {"messageContent": "联系 case@example.invalid"},
        {"campaignName": "咨询 13800138000"},
        {"campaignId": "synthetic@example.invalid"},
        {"nested": [{"value": 13800138000}]},
    ],
)
def test_sensitive_values_and_detail_requests(value: object) -> None:
    with pytest.raises(PiiBlockedError):
        PiiGuardrail().check(value)


def test_multiple_families_in_one_message() -> None:
    detected = StructuredPiiDetector().detect(
        "合成 138-0013-8000，case@example.invalid；110101199001018009；4111 1111 1111 1111"
    )
    assert {e.normalized_family for e in detected} == {
        "PHONE",
        "EMAIL",
        "GOVERNMENT_ID_CN",
        "BANK_CARD",
    }


@pytest.mark.parametrize("real", [True, False])
@pytest.mark.parametrize("failure", [True, False])
def test_block_before_storage_or_model_and_no_leak(
    real: bool, failure: bool, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    exporter = InMemorySpanExporter()
    telemetry = Telemetry(exporter=exporter)
    app = create_app(settings(real=real), trace_runtime=telemetry)
    sentinel = "synthetic@example.invalid"
    with TestClient(app) as client:
        service = app.state.investigations
        run, store = AsyncMock(), AsyncMock()
        monkeypatch.setattr(service._investigator._agent, "run", run)
        monkeypatch.setattr(service._repository, "create", store)
        if failure:

            def fail(_: str) -> None:
                raise RuntimeError(sentinel)

            monkeypatch.setattr(service._guardrail._structured, "detect", fail)
        response = client.post(
            "/internal/v1/investigations/start",
            headers={"X-PulseFlow-Agent-Token": "fake-internal-token"},
            json={"question": sentinel},
        )
        assert response.status_code == 422
        assert response.json()["detail"] == (
            "pii_validator_unavailable" if failure else "pii_detected"
        )
        run.assert_not_called()
        store.assert_not_called()
        assert sentinel not in response.text + caplog.text
        assert sentinel not in "".join(span.to_json() for span in exporter.get_finished_spans())


@pytest.mark.parametrize("unsafe_request", [True, False])
async def test_lookup_name_is_checked_in_both_directions(unsafe_request: bool) -> None:
    config = settings()
    sentinel = "synthetic@example.invalid"
    calls = 0

    def java(_: httpx.Request) -> httpx.Response:
        assert not unsafe_request
        return httpx.Response(
            200,
            json={
                "metadata": {
                    "queryId": str(uuid4()),
                    "generatedAt": "2026-12-29T08:00:00Z",
                    "source": "campaign-lookup",
                    "dataVersion": None,
                    "warnings": [],
                },
                "candidates": [
                    {
                        "campaignId": 1,
                        "draftId": None,
                        "name": sentinel,
                        "channel": "IN_APP",
                        "status": "CLOSED",
                        "scheduledAt": None,
                        "revision": 1,
                        "executionStatus": "DONE",
                        "approvalStatus": None,
                    }
                ],
            },
        )

    def model(_: list[ModelMessage], info: AgentInfo) -> ModelResponse:
        nonlocal calls
        calls += 1
        assert calls == 1
        selector = {"name": sentinel} if unsafe_request else {"recent": True}
        return ModelResponse(parts=[ToolCallPart("lookup_campaign", {"request": selector})])

    async with httpx.AsyncClient(transport=httpx.MockTransport(java)) as http:
        agent = GrowthInvestigator(
            config, PiiGuardrail(), PulseFlowApiClient(config, http), model=FunctionModel(model)
        )
        with pytest.raises(PiiBlockedError):
            await agent.run("查找合成活动")
    assert calls == 1


@pytest.mark.parametrize(
    "value",
    [
        "138 0013 8000 139 0013 9000",
        "6222021234567890128",
        "6222 0212 3456 7890 128",
        "把用户的身份证给我",
        "请导出用户的手机和电子邮件",
        "列出用户联系方式",
    ],
)
def test_additional_personal_data(value: str) -> None:
    with pytest.raises(PiiBlockedError):
        PiiGuardrail().check(value)


@pytest.mark.parametrize(
    "observation",
    [
        "CAMPAIGN=13800138000 status=CLOSED",
        "candidates=1: campaignId=4111111111111111 draftId=12 name=合成活动 channel=EMAIL",
        "CTR rows=1: CHANNEL=EMAIL value=1 sampleSize=1",
    ],
)
def test_trust_rendered_selectors_only(observation: str) -> None:
    guard = PiiGuardrail()
    guard.check_observation(observation)
    with pytest.raises(PiiBlockedError):
        guard.check(observation)
    with pytest.raises(PiiBlockedError):
        guard.check_observation(observation + " name=13800138000")
