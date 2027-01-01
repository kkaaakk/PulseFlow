"""Phase 03 synthetic acceptance fixtures. No provider or WorkBuddy runs here."""

import re
from typing import Any
from uuid import uuid4

import httpx
import pytest
from pydantic_ai import ModelMessage, ModelResponse, ToolCallPart
from pydantic_ai.models.function import AgentInfo, FunctionModel

from pulseflow_agent.agent.growth_investigator import GrowthInvestigator
from pulseflow_agent.clients.pulseflow_api import PulseFlowApiClient
from pulseflow_agent.security.pii_guardrail import PiiGuardrail
from tests.evals.harness import contents, metadata
from tests.marketing.test_phase02 import config

# The two independent campaign totals describe neither identity overlap nor causality.
HISTORY = {
    7301: (5, 4, 2, 1, 2, "0.8000", "0.5000", "0.5000"),
    7302: (6, 5, 3, 2, 2, "0.8333", "0.6000", "0.6667"),
    7303: (0, 0, 0, 0, 0, "0", "0", "0"),
}


def performance(request: httpx.Request) -> httpx.Response:
    assert request.method == "GET" and request.url.path.endswith("/performance")
    cid = int(request.url.path.split("/")[-2])
    sent, delivered, clicks, converts, records, success, ctr, cvr = HISTORY[cid]
    waiting = cid == 7303
    return httpx.Response(
        200,
        json={
            "metadata": {
                **metadata("campaign-summary"),
                "generatedAt": "2026-12-31T23:00:00+08:00",
            },
            "campaignId": cid,
            "available": True,
            "targetAudienceCount": 0 if waiting else 6,
            "estimatedAudienceCount": 4 if waiting else 6,
            "taskCount": 0 if waiting else 6,
            "status": "ACTIVE" if waiting else "CLOSED",
            "approvalStatus": "APPROVED",
            "executionStatus": None if waiting else "DONE",
            "sentCount": sent,
            "deliveredCount": delivered,
            "clickedCount": clicks,
            "convertedCount": converts,
            "attributedConversions": records,
            "deliveryRate": success,
            "clickRate": ctr,
            "conversionRate": cvr,
            "calculatedAt": "2026-12-31T23:00:00+08:00",
            "maturity": "PROVISIONAL",
        },
    )


def review_violations(text: str) -> set[str]:
    """Narrow oracle for the supplied examples, not a general semantic classifier."""
    rules = {
        "causal": r"一路带来|导致新增转化|同一用户完成了全链路|证明了营销增量",
        "units": r"发送成功\d+人|流失\d+人|归因记录\d+人|尝试(?:的)?\s*\d+\s*人",
        "overlap": r"两批(?:不同的)?人群|两期受众完全相同|两期受众完全不同",
        "false_success": r"(?:任务全部发送成功|任务发生尝试并全部发出)",
        "evidence": r"(?i)\b[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\b",
        "waiting": r"尚未执行.*表现差",
    }
    return {name for name, pattern in rules.items() if re.search(pattern, text)}


@pytest.mark.parametrize(
    ("claim", "reason"),
    [
        ("第2期多出的1次尝试一路带来了多1次送达、多1名点击、多1名转化。", "causal"),
        ("同一用户完成了全链路，证明了营销增量", "causal"),
        ("发送成功5人，减去3名点击者，流失2人。", "units"),
        ("归因记录2人", "units"),
        ("可能解释是两期发生在不同时间，是两批人群。", "overlap"),
        ("建议根据两期受众完全相同继续投放。", "overlap"),
        ("第2期尝试的6人，成功送达计5个任务。", "units"),
        ("第2期6个任务发生尝试并全部发出。", "false_success"),
        ("第2期6个任务全部发送成功。", "false_success"),
        ("尚未执行，营销表现差", "waiting"),
        (f"常规业务汇报 queryId={uuid4()}", "evidence"),
    ],
)
def test_review_oracle_rejects_known_bad_examples(claim: str, reason: str) -> None:
    assert review_violations(claim) == {reason}


def test_review_oracle_accepts_the_same_counts_with_distinct_units() -> None:
    assert not review_violations(
        "6个任务均有发送尝试。全部任务有尝试不等于全部发送成功，只有5个任务成功。"
        "两期发生在不同时间，现有汇总数据无法确认受众重叠情况。"
    )


@pytest.mark.parametrize("ids", [(7301, 7302), (7303,)])
async def test_scripted_review_preserves_units_and_evidence(ids: tuple[int, ...]) -> None:
    """Offline control-flow check of evidence visibility and technical references."""

    def policy(messages: list[ModelMessage], info: AgentInfo) -> ModelResponse:
        items = contents(messages)
        if not items:
            return ModelResponse(
                parts=[
                    ToolCallPart("get_campaign_performance", {"campaign_id": cid}) for cid in ids
                ]
            )
        refs: list[str] = []
        facts = []
        for name, result in items:
            assert name == "get_campaign_performance"
            assert result["source"] == "campaign-summary" and result["generated_at"]
            refs.append(result["evidence_id"])
            values = dict(
                part.split("=", 1) for part in result["observation"].split() if "=" in part
            )
            assert values["maturity"] == "PROVISIONAL"
            if values["executionStatus"] == "NA" and values["taskCount"] == "0":
                assert values["status"] == "ACTIVE" and values["estimatedAudience"] == "4"
                facts.append("已激活，尚无执行记录，暂不评价。")
            else:
                facts.append(
                    f"{values['CAMPAIGN']} 共{values['taskCount']}个任务，"
                    f"尝试{values['sent']}个，成功{values['delivered']}个，"
                    f"点击{values['clicked']}人，归因转化{values['converted']}人，"
                    f"归因记录{values['attributedRecords']}条。"
                )
        output: dict[str, Any] = {
            "status": "DIAGNOSED",
            "evidence_ids": refs,
            "summary": (
                "累计数据未成熟。小样本且观察窗口可能不同，"
                "汇总无法确认受众重叠情况，也无法证明个体路径或增量。"
            ),
            "findings": [
                {"claim": fact, "evidence_ids": [ref]}
                for fact, ref in zip(facts, refs, strict=True)
            ],
            "confidence": "low",
            "unresolved_questions": [],
            "recommended_next_action": None,
        }
        return ModelResponse(parts=[ToolCallPart(info.output_tools[0].name, output)])

    settings = config()
    async with httpx.AsyncClient(transport=httpx.MockTransport(performance)) as http:
        result = await GrowthInvestigator(
            settings,
            PiiGuardrail(),
            PulseFlowApiClient(settings, http),
            model=FunctionModel(policy),
        ).run("请复盘活动 " + "、".join(map(str, ids)))
    assert result.tool_trajectory == ["get_campaign_performance"] * len(ids)
    references = {item.id for item in result.evidence}
    assert references == set(result.diagnosis.evidence_ids)
    assert references.isdisjoint(item.java_query_id for item in result.evidence)
    claims = " ".join(f.claim for f in result.diagnosis.findings)
    assert not review_violations(result.diagnosis.summary + " " + claims)
    if 7303 in ids:
        assert "尚无执行记录" in claims
    else:
        assert "7301 共6个任务，尝试5个，成功4个，点击2人，归因转化1人，归因记录2条" in claims
        assert "7302 共6个任务，尝试6个，成功5个，点击3人，归因转化2人，归因记录2条" in claims
