"""Investigation state stays separate from visible conversation messages."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import TYPE_CHECKING, Any, Literal
from uuid import uuid4

from opentelemetry import trace
from pydantic import BaseModel, ConfigDict, Field

from pulseflow_agent.domain.campaign_proposal import (
    CampaignProposal,
    ProposalRecord,
)
from pulseflow_agent.domain.contracts import ToolMetadata, WireModel, safe_query

if TYPE_CHECKING:
    from pulseflow_agent.workspace.repository import InvestigationRepository

InvestigationStatus = Literal[
    "RUNNING", "COMPLETED", "INSUFFICIENT_EVIDENCE", "BUDGET_EXHAUSTED", "FAILED", "CANCELLED"
]
HypothesisStatus = Literal["OPEN", "SUPPORTED", "WEAKENED", "REJECTED"]


class Evidence(BaseModel):
    model_config = ConfigDict(extra="forbid")

    id: str
    tool_name: str
    source: str
    observation: str
    query: dict[str, object]
    data_version: str | None
    warnings: list[str]
    trace_id: str | None
    collected_at: datetime
    java_query_id: str
    scope_version: int = 0


class Hypothesis(BaseModel):
    model_config = ConfigDict(extra="forbid")

    id: str
    statement: str = Field(min_length=1, max_length=1000)
    status: HypothesisStatus
    supporting_evidence_ids: list[str] = Field(max_length=20)
    contradicting_evidence_ids: list[str] = Field(max_length=20)
    reason: str | None = Field(max_length=2000)
    confidence: Literal["low", "medium", "high"] | None
    scope_version: int
    created_at: datetime
    updated_at: datetime


class AgentMessage(BaseModel):
    role: Literal["USER", "ASSISTANT"]
    content: str = Field(max_length=4000)
    created_at: datetime
    diagnosis: Diagnosis | None = None


class Finding(BaseModel):
    claim: str = Field(min_length=1, max_length=2000)
    evidence_ids: list[str] = Field(default_factory=list)


class Diagnosis(BaseModel):
    status: Literal["DIAGNOSED", "INSUFFICIENT_EVIDENCE"]
    summary: str = Field(min_length=1, max_length=4000)
    findings: list[Finding]
    evidence_ids: list[str]
    unresolved_questions: list[str]
    confidence: Literal["low", "medium", "high"]
    recommended_next_action: str | None


class ToolObservation(BaseModel):
    evidence_id: str | None
    observation: str
    warnings: list[str] = Field(default_factory=list)
    source: str | None = None
    generated_at: datetime | None = None


class InvestigationResult(BaseModel):
    diagnosis: Diagnosis
    evidence: list[Evidence]
    tool_trajectory: list[str]
    investigation_id: str | None = None
    hypotheses: list[Hypothesis] = Field(default_factory=list)
    proposals: list[ProposalRecord] = Field(default_factory=list)


class Investigation(BaseModel):
    id: str
    goal: str
    status: InvestigationStatus
    scope: str | None
    scope_version: int
    created_at: datetime
    updated_at: datetime
    final_diagnosis: Diagnosis | None
    evidence: list[Evidence]
    hypotheses: list[Hypothesis]
    messages: list[AgentMessage]
    tool_trajectory: list[str]
    proposals: list[ProposalRecord] = Field(default_factory=list)


@dataclass
class InvestigationWorkspace:
    """Mutable per-run view backed by Agent-owned storage when configured."""

    goal: str
    id: str | None = None
    status: InvestigationStatus = "RUNNING"
    scope: str | None = None
    scope_version: int = 0
    repository: InvestigationRepository | None = None
    evidence: list[Evidence] = field(default_factory=list)
    hypotheses: list[Hypothesis] = field(default_factory=list)
    messages: list[AgentMessage] = field(default_factory=list)
    tool_trajectory: list[str] = field(default_factory=list)
    proposals: list[ProposalRecord] = field(default_factory=list)

    # 要求工作区已经持久化且证据来自当前范围，先保存绑定 owner_id 的提案记录，
    # 再更新内存列表并返回记录。
    async def add_proposal(
        self, proposal: CampaignProposal, owner_id: int
    ) -> ProposalRecord:
        if self.id is None or self.repository is None:
            raise ValueError("proposal requires a persisted investigation")
        self._validate_evidence(proposal.supporting_evidence_ids)
        item = ProposalRecord(
            id=str(uuid4()),
            investigation_id=self.id,
            owner_id=owner_id,
            proposal=proposal,
            status="GENERATED",
            scope_version=self.scope_version,
            created_at=datetime.now(UTC),
            updated_at=datetime.now(UTC),
        )
        await self.repository.add_proposal(self.id, item)
        self.proposals.append(item)
        return item

    # 先持久化工具名再追加本轮轨迹；未配置仓储时仅更新内存轨迹。
    async def record_tool(self, name: str) -> None:
        if self.repository is not None and self.id is not None:
            await self.repository.append_tool(self.id, name)
        self.tool_trajectory.append(name)

    # 组合 Java 查询元数据、压缩观察、安全查询参数和当前 trace ID，先持久化再加入当前范围证据。
    async def add_evidence(
        self, name: str, metadata: ToolMetadata, observation: str, query: WireModel
    ) -> Evidence:
        context = trace.get_current_span().get_span_context()
        trace_id = f"{context.trace_id:032x}" if context.is_valid else None
        item = Evidence(
            id=str(uuid4()),
            tool_name=name,
            source=metadata.source,
            observation=observation,
            query=safe_query(query),
            data_version=metadata.data_version,
            warnings=list(metadata.warnings),
            trace_id=trace_id,
            collected_at=datetime.now(UTC),
            java_query_id=str(metadata.query_id),
            scope_version=self.scope_version,
        )
        if self.repository is not None and self.id is not None:
            await self.repository.add_evidence(self.id, item)
        self.evidence.append(item)
        return item

    # 校验支持与反对证据均属当前范围且不重叠，创建 OPEN 假设并持久化后返回。
    async def propose_hypothesis(
        self,
        statement: str,
        supporting: list[str],
        contradicting: list[str],
        reason: str | None = None,
    ) -> Hypothesis:
        self._validate_evidence(supporting + contradicting)
        if set(supporting) & set(contradicting):
            raise ValueError("same evidence cannot support and contradict a hypothesis")
        now = datetime.now(UTC)
        item = Hypothesis(
            id=str(uuid4()),
            statement=statement,
            status="OPEN",
            supporting_evidence_ids=supporting,
            contradicting_evidence_ids=contradicting,
            reason=reason,
            confidence=None,
            scope_version=self.scope_version,
            created_at=now,
            updated_at=now,
        )
        if self.repository is not None and self.id is not None:
            await self.repository.add_hypothesis(self.id, item)
        self.hypotheses.append(item)
        return item

    # 只更新当前范围内的假设；支持或削弱状态必须有相应证据，校验后持久化并替换内存记录。
    async def update_hypothesis(
        self,
        hypothesis_id: str,
        status: HypothesisStatus,
        supporting: list[str],
        contradicting: list[str],
        reason: str,
        confidence: Literal["low", "medium", "high"] | None = None,
    ) -> Hypothesis:
        self._validate_evidence(supporting + contradicting)
        if set(supporting) & set(contradicting):
            raise ValueError("same evidence cannot support and contradict a hypothesis")
        if status == "SUPPORTED" and not supporting:
            raise ValueError("supported hypothesis needs supporting evidence")
        if status == "WEAKENED" and not contradicting:
            raise ValueError("weakened hypothesis needs contradicting evidence")
        for index, old in enumerate(self.hypotheses):
            if old.id != hypothesis_id or old.scope_version != self.scope_version:
                continue
            updated = Hypothesis.model_validate(
                {
                    **old.model_dump(),
                    "status": status,
                    "supporting_evidence_ids": supporting,
                    "contradicting_evidence_ids": contradicting,
                    "reason": reason,
                    "confidence": confidence,
                    "updated_at": datetime.now(UTC),
                }
            )
            if self.repository is not None and self.id is not None:
                await self.repository.update_hypothesis(self.id, updated)
            self.hypotheses[index] = updated
            return updated
        raise ValueError("hypothesis_not_found_in_current_scope")

    # 规范化新范围，未变化则保留版本；变化时先按旧版本持久化，
    # 再递增版本并将旧范围假设标记为已被替代。
    async def change_scope(self, description: str) -> int:
        description = description.strip()
        if not description or len(description) > 1000:
            raise ValueError("scope cannot be empty")
        if description == self.scope:
            return self.scope_version
        if self.repository is not None and self.id is not None:
            await self.repository.change_scope(self.id, description, self.scope_version)
        self.scope = description
        self.scope_version += 1
        now = datetime.now(UTC)
        self.hypotheses = [
            item.model_copy(
                update={
                    "status": "REJECTED",
                    "reason": "superseded_by_scope_change",
                    "updated_at": now,
                }
            )
            if item.scope_version < self.scope_version and item.status != "REJECTED"
            else item
            for item in self.hypotheses
        ]
        return self.scope_version

    # 创建带 UTC 时间的用户或助手可见消息，可附诊断；先保存再追加至工作区消息列表。
    async def add_message(
        self,
        role: Literal["USER", "ASSISTANT"],
        content: str,
        diagnosis: Diagnosis | None = None,
    ) -> None:
        item = AgentMessage(
            role=role, content=content, created_at=datetime.now(UTC), diagnosis=diagnosis
        )
        if self.repository is not None and self.id is not None:
            await self.repository.add_message(self.id, item)
        self.messages.append(item)

    # 先持久化调查终态与诊断，再更新内存状态并追加包含诊断摘要的助手消息。
    async def finish(self, status: InvestigationStatus, diagnosis: Diagnosis) -> None:
        if self.repository is not None and self.id is not None:
            await self.repository.finish(self.id, status, diagnosis)
        self.status = status
        self.messages.append(
            AgentMessage(
                role="ASSISTANT",
                content=diagnosis.summary,
                created_at=datetime.now(UTC),
                diagnosis=diagnosis,
            )
        )

    def context_payload(self) -> dict[str, Any]:
        """The exact visible values, checked before adding rendering labels."""
        prior = (
            self.messages[:-1]
            if self.messages and self.messages[-1].role == "USER"
            else self.messages
        )
        return {
            "goal": self.goal,
            "scope": self.scope or "overall",
            "recent": [{"role": item.role, "content": item.content} for item in prior[-4:]],
            "facts": [
                {
                    "id": item.id,
                    "status": "CURRENT"
                    if item.scope_version == self.scope_version
                    else "BACKGROUND",
                    "observation": item.observation,
                }
                for item in self.evidence[-12:]
            ],
            "hypotheses": [
                {"id": item.id, "status": item.status, "statement": item.statement}
                for item in self.hypotheses[-8:]
            ],
        }

    # 将受限上下文渲染为不超过六千字符的模型文本，明确历史范围证据仅供背景参考。
    def context_text(self) -> str:
        content = self.context_payload()
        recent = [f"{item['role']}: {item['content']}" for item in content["recent"]]
        facts = [
            f"{item['id']} [{item['status']}]: {item['observation']}" for item in content["facts"]
        ]
        hypotheses = [
            f"{item['id']} [{item['status']}]: {item['statement']}"
            for item in content["hypotheses"]
        ]
        return (
            f"Investigation goal: {content['goal']}\nCurrent scope: {content['scope']}\n"
            + "Prior visible conversation:\n"
            + "\n".join(recent)
            + "\nEvidence (BACKGROUND is historical, not proof for current scope):\n"
            + "\n".join(facts)
            + "\nHypotheses:\n"
            + "\n".join(hypotheses)
        )[:6000]

    # 要求引用 ID 集合是当前范围 evidence_ids 的子集，未知或历史范围证据均拒绝。
    def _validate_evidence(self, ids: list[str]) -> None:
        if not set(ids).issubset(self.evidence_ids):
            raise ValueError("hypothesis references unknown or historical evidence")

    # 返回当前 scope_version 下的证据 ID 集合，排除历史范围证据。
    @property
    def evidence_ids(self) -> set[str]:
        return {item.id for item in self.evidence if item.scope_version == self.scope_version}
