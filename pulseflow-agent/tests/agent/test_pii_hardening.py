"""Exercise the production guardrail with synthetic data and mocked Java/LLM I/O."""

import json
from pathlib import Path
from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
import phonenumbers
import pytest
from pydantic_ai import ModelMessage, ModelResponse, ToolCallPart
from pydantic_ai.models.function import AgentInfo, FunctionModel

from pulseflow_agent.agent.growth_investigator import GrowthInvestigator
from pulseflow_agent.clients.pulseflow_api import PulseFlowApiClient
from pulseflow_agent.security.pii_guardrail import PiiBlockedError, PiiGuardrail
from pulseflow_agent.security.structured_pii import StructuredPiiDetector
from tests.agent.test_safety import final_response
from tests.test_foundation import settings

HISTORICAL = json.loads(
    (Path(__file__).parents[1] / "fixtures/invalid_dotted_ip.json").read_text(encoding="utf-8")
)["cases"]
VALID = [
    ("13800138000", "PHONE"),
    ("+86 138 0013 8000", "PHONE"),
    ("138 0013 8000", "PHONE"),
    ("138-0013-8000", "PHONE"),
    ("联系电话:13800138000", "PHONE"),
    ("+1 202-555-0123", "PHONE"),
    ("110101199001018009", "GOVERNMENT_ID_CN"),
    ("synthetic@example.invalid", "EMAIL"),
    ("4111 1111 1111 1111", "BANK_CARD"),
    ("4111-1111-1111-1111", "BANK_CARD"),
]
NEGATIVE = [c["text"] for c in HISTORICAL] + [
    "网络 192.0.2.1 和 198.51.100.42",
    "IPv6 2001:db8::1 和 ::ffff:192.0.2.1",
    "IPv6 2001:db8:138:0013:8000::1",
    "版本 1.38.0013.8000",
    "金额 198.51，预算 1380013.80 元",
    "活动 ID campaign-202610100001",
    "订单号 ORD20261010138001380001234",
    "长数字 99999999999999999999999999999",
    "110101199001018000",  # wrong checksum
    "卡号 4111111111111112",  # wrong checksum
    "手机号字段为空；银行卡绑定率；身份证数据质量；年龄段统计",
    "分析国庆期间广州地区的 CTR",
    "550e8400-e29b-41d4-a716-446655440000",
    "138.0013.8000",  # documented policy boundary: ambiguous dotted notation
]


@pytest.mark.parametrize(("text", "family"), VALID)
def test_validated_local_categories(text: str, family: str) -> None:
    assert StructuredPiiDetector().detect(text)[0].normalized_family == family
    with pytest.raises(PiiBlockedError):
        PiiGuardrail().check(text)


@pytest.mark.parametrize("text", NEGATIVE)
def test_near_negatives_pass(text: str) -> None:
    assert StructuredPiiDetector().detect(text) == []
    PiiGuardrail().check(text)


# 验证历史 IP 误报及严格电话分组规则不再回归。
@pytest.mark.parametrize("case", HISTORICAL, ids=[c["id"] for c in HISTORICAL])
def test_historical_ip_root_cause_and_strict_grouping(case: dict[str, object]) -> None:
    text = str(case["text"])
    old = list(phonenumbers.PhoneNumberMatcher(text, "CN"))
    assert len(old) == 1 and phonenumbers.is_valid_number(old[0].number)
    assert phonenumbers.region_code_for_number(old[0].number) == "CN"
    assert not list(
        phonenumbers.PhoneNumberMatcher(text, "CN", leniency=phonenumbers.Leniency.STRICT_GROUPING)
    )
    assert StructuredPiiDetector().detect(text) == []


# 验证本地校验器异常时调查停止，不放行未经验证的内容。
def test_local_validator_failure_is_closed(monkeypatch: pytest.MonkeyPatch) -> None:
    # 模拟本地结构检测器故障，驱动守卫失败分支。
    def failure(_: str) -> list[object]:
        raise RuntimeError("do not expose text or credentials")

    guard = PiiGuardrail()
    monkeypatch.setattr(guard._structured, "detect", failure)
    with pytest.raises(PiiBlockedError, match="pii_validator_unavailable") as error:
        guard.check("张三")
    assert "张三" not in str(error.value) and "credentials" not in str(error.value)


# 验证含 PII 的真实 Agent 输入在模型调用前被阻断。
@pytest.mark.parametrize("text", ["13800138000", "110101199001018009", "4111111111111111"])
async def test_actual_agent_prompt_blocks_before_model(
    text: str,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    config = settings(real=True)
    async with httpx.AsyncClient() as http:
        investigator = GrowthInvestigator(
            config,
            PiiGuardrail(),
            PulseFlowApiClient(config, http),
            model=FunctionModel(lambda _m, _i: ModelResponse(parts=[])),
        )
        model_run = AsyncMock()
        monkeypatch.setattr(investigator._agent, "run", model_run)
        with pytest.raises(PiiBlockedError, match="pii_detected"):
            await investigator.run(text)
        model_run.assert_not_awaited()


# 验证安全聚合业务问题能够进入模拟模型。
async def test_actual_agent_business_text_reaches_mock_model() -> None:
    calls = 0

    # 模拟接收安全问题的模型并记录调用情况。
    async def model(_: list[ModelMessage], info: AgentInfo) -> ModelResponse:
        nonlocal calls
        calls += 1
        return final_response(
            info,
            {
                "status": "INSUFFICIENT_EVIDENCE",
                "summary": "缺少业务证据",
                "findings": [],
                "evidence_ids": [],
                "unresolved_questions": ["业务指标是什么？"],
                "confidence": "low",
                "recommended_next_action": None,
            },
        )

    config = settings(real=True)
    async with httpx.AsyncClient() as http:
        result = await GrowthInvestigator(
            config,
            PiiGuardrail(),
            PulseFlowApiClient(config, http),
            model=FunctionModel(model),
        ).run("分析国庆期间广州地区的 CTR")
        assert result.diagnosis.status == "INSUFFICIENT_EVIDENCE" and calls == 1


# 验证 Java 工具响应中的 PII 不会进入下一次模型请求。
async def test_actual_java_tool_pii_cannot_reach_next_model() -> None:
    calls = 0

    # 驱动工具调用后的模型步骤，供断言危险工具结果被提前拦截。
    async def model(_: list[ModelMessage], _info: AgentInfo) -> ModelResponse:
        nonlocal calls
        calls += 1
        assert calls == 1, "PII reached the next model request"
        return ModelResponse(
            parts=[
                ToolCallPart(
                    "query_metric",
                    {
                        "request": {
                            "metric": "CTR",
                            "time_range": {
                                "fromInclusive": "2026-09-01T00:00:00+08:00",
                                "toExclusive": "2026-09-08T00:00:00+08:00",
                            },
                            "dimensions": ["CHANNEL"],
                        }
                    },
                )
            ]
        )

    # 为工具安全测试提供可注入危险维度值的 HTTP 传输替身。
    def transport(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "metadata": {
                    "queryId": str(uuid4()),
                    "generatedAt": "2026-09-25T00:00:00Z",
                    "dataVersion": None,
                    "source": "campaign-facts",
                    "warnings": [],
                },
                "metric": "CTR",
                "timeRange": {
                    "fromInclusive": "2026-09-01T00:00:00+08:00",
                    "toExclusive": "2026-09-08T00:00:00+08:00",
                },
                "dimensions": ["CHANNEL"],
                "rows": [
                    {"dimensions": {"CHANNEL": "13800138000"}, "value": "0.1000", "sampleSize": 10}
                ],
                "sampleSize": 10,
            },
        )

    config = settings(real=True)
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        with pytest.raises(PiiBlockedError, match="blocked_tool_value"):
            await GrowthInvestigator(
                config,
                PiiGuardrail(),
                PulseFlowApiClient(config, http),
                model=FunctionModel(model),
            ).run("调查 Campaign 点击率")
        assert calls == 1


# 验证结构化检测不加载 NLP 模型。
def test_no_model_is_loaded(monkeypatch: pytest.MonkeyPatch) -> None:
    import spacy

    monkeypatch.setattr(spacy, "load", lambda *_a, **_kw: pytest.fail("No NER model allowed"))
    assert StructuredPiiDetector().detect("手机号字段为空") == []
