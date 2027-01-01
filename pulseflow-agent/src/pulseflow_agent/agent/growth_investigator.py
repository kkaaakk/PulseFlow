"""One Pydantic AI agent that chooses Java read-only tools dynamically."""

from asyncio import CancelledError, shield
from collections.abc import Awaitable, Callable
from datetime import datetime, timedelta, timezone
from typing import Literal

from openai.types.chat import ChatCompletion
from opentelemetry import trace
from pydantic_ai import Agent, ModelResponse, ModelRetry, RunContext, ToolDefinition
from pydantic_ai.capabilities import PrepareTools
from pydantic_ai.exceptions import UsageLimitExceeded
from pydantic_ai.models import Model
from pydantic_ai.models.openai import OpenAIChatModel
from pydantic_ai.models.test import TestModel
from pydantic_ai.providers.openai import OpenAIProvider
from pydantic_ai.usage import RequestUsage, RunUsage, UsageLimits

from pulseflow_agent.agent.dependencies import (
    AgentDependencies,
    OperatorContext,
    ProposalContext,
)
from pulseflow_agent.agent.instructions import GROWTH_INVESTIGATOR_INSTRUCTIONS, SOP_DIGEST
from pulseflow_agent.agent.observations import (
    attribution_observation,
    audience_observation,
    compare_observation,
    lookup_observation,
    performance_observation,
    query_observation,
)
from pulseflow_agent.clients.pulseflow_api import PulseFlowApiClient, ToolClientError
from pulseflow_agent.config import AgentSettings
from pulseflow_agent.domain.campaign_proposal import CampaignProposal
from pulseflow_agent.domain.contracts import (
    AttributionArgs,
    BreakdownMetricArgs,
    CampaignLookupArgs,
    CampaignLookupResponse,
    CampaignPerformanceArgs,
    CompareMetricArgs,
    PerformanceResponse,
    PreviewAudienceArgs,
    QueryMetricArgs,
    RecallAudience,
    ToolResponse,
    WireModel,
)
from pulseflow_agent.domain.investigation import (
    Diagnosis,
    Hypothesis,
    HypothesisStatus,
    InvestigationResult,
    InvestigationWorkspace,
    ToolObservation,
)
from pulseflow_agent.observability.tracing import Telemetry
from pulseflow_agent.security.pii_guardrail import PiiBlockedError, PiiGuardrail


class MeteredChatModel(OpenAIChatModel):
    """Keep the wire counts even when the pricing catalog cannot map a model."""

    def _map_usage(self, response: ChatCompletion) -> RequestUsage:
        usage = super()._map_usage(response)
        if response.usage is not None:
            usage.input_tokens = response.usage.prompt_tokens
            usage.output_tokens = response.usage.completion_tokens
        return usage


# 按 settings 创建离线 TestModel 或真实 OpenAI 兼容模型；关闭客户端隐式重试，使请求预算可观测。
def create_model(settings: AgentSettings) -> TestModel | OpenAIChatModel:
    if settings.is_test_model:
        # Offline startup is honest about having gathered no business evidence.
        # Scenario tests override this with FunctionModel to exercise tool choice.
        return TestModel(
            call_tools=[],
            custom_output_args={
                "status": "INSUFFICIENT_EVIDENCE",
                "summary": "Offline test model did not investigate business data.",
                "findings": [],
                "evidence_ids": [],
                "unresolved_questions": [
                    "A real model and Java data are needed for investigation."
                ],
                "confidence": "low",
                "recommended_next_action": None,
            },
        )
    api_key = settings.pulseflow_agent_api_key
    assert api_key is not None  # validated by AgentSettings
    provider = OpenAIProvider(
        api_key=api_key.get_secret_value(),
        base_url=(
            str(settings.pulseflow_agent_base_url) if settings.pulseflow_agent_base_url else None
        ),
    )
    # Wire retries are otherwise invisible to PydanticAI UsageLimits.
    provider.client.max_retries = 0
    name = settings.pulseflow_agent_model.removeprefix("openai:")
    return MeteredChatModel(
        name,
        provider=provider,
        settings={"extra_body": {"thinking": {"type": "disabled"}}}
        if name == "deepseek-flash"
        else None,
    )


# 把配置中的模型请求、工具调用及输入输出 token 上限转换为本次运行的 UsageLimits。
def create_usage_limits(settings: AgentSettings) -> UsageLimits:
    return UsageLimits(
        request_limit=settings.pulseflow_agent_max_model_requests,
        tool_calls_limit=settings.pulseflow_agent_max_tool_calls,
        input_tokens_limit=settings.pulseflow_agent_max_input_tokens,
        output_tokens_limit=settings.pulseflow_agent_max_output_tokens,
    )


class GrowthInvestigator:
    # 装配设置、PII 守卫、Java 客户端与遥测，创建返回 Diagnosis 的 Agent 并注册工具。
    def __init__(
        self,
        settings: AgentSettings,
        guardrail: PiiGuardrail,
        pulseflow: PulseFlowApiClient,
        model: Model | None = None,
        telemetry: Telemetry | None = None,
    ) -> None:
        self._settings = settings
        self._guardrail = guardrail
        self._pulseflow = pulseflow
        self.telemetry = telemetry or Telemetry()
        self._agent: Agent[AgentDependencies, Diagnosis] = Agent(
            model or create_model(settings),
            deps_type=AgentDependencies,
            output_type=Diagnosis,
            instructions=GROWTH_INVESTIGATOR_INSTRUCTIONS,
            retries={"output": 1},
            name="growth_investigator",
            capabilities=[
                self.telemetry.agent_instrumentation(),
                PrepareTools(self._prepare_tools),
            ],
        )
        self._register_tools()

    def _prepare_tools(
        self, ctx: RunContext[AgentDependencies], tools: list[ToolDefinition]
    ) -> list[ToolDefinition]:
        # Save is single-use. Finish with the receipt instead of another tool round.
        if ctx.deps.proposal_created:
            return []
        if ctx.deps.proposal_context is not None:
            names = {"preview_audience", "persist_campaign_proposal"}
            return [t for t in tools if t.name in names]
        # Reserve space for the diagnosis if repeating the tool schemas would
        # exceed the remaining budget. UsageLimits still checks the actual totals.
        remaining = self._settings.pulseflow_agent_max_input_tokens - ctx.usage.input_tokens
        if ctx.usage.requests and remaining < ctx.usage.input_tokens / ctx.usage.requests:
            return []
        if (
            ctx.usage.requests
            and ctx.deps.workspace.tool_trajectory[-1:] == ["lookup_campaign"]
            and remaining < 2 * ctx.usage.input_tokens
        ):
            # After resolving a campaign, prioritize its aggregate reads.
            return [
                t
                for t in tools
                if t.name.endswith("_metric")
                or t.name.startswith("get_")
                or t.name == "lookup_campaign"
            ]
        return tools

    # 先对 observation 和元数据执行 PII 检查，再保存带查询来源的 Evidence；
    # 只向模型返回紧凑观察与证据 ID。
    async def _save(
        self,
        ctx: RunContext[AgentDependencies],
        name: str,
        args: WireModel,
        response: ToolResponse,
        observation: str,
    ) -> ToolObservation:
        metadata = response.metadata
        if isinstance(response, CampaignLookupResponse):
            ctx.deps.guardrail.check([item.name for item in response.candidates])
        ctx.deps.guardrail.check_observation(observation)
        ctx.deps.guardrail.check(
            {
                "source": metadata.source,
                "dataVersion": metadata.data_version,
                "warnings": metadata.warnings,
            }
        )
        evidence = await ctx.deps.workspace.add_evidence(name, metadata, observation, args)
        trace.get_current_span().set_attributes(
            {
                "evidence.id": evidence.id,
                "tool.name": name,
                "investigation.id": ctx.deps.workspace.id or "ephemeral",
            }
        )
        return ToolObservation(
            evidence_id=evidence.id,
            observation=observation,
            warnings=list(metadata.warnings),
            source=metadata.source,
            generated_at=metadata.generated_at,
        )

    # 注册只读业务工具、调查状态工具及受授权控制的提案保存工具，同时安装上下文和最终诊断校验器。
    def _register_tools(self) -> None:
        agent = self._agent

        # 先检查实际可见上下文，再渲染模型指令；存在提案授权时仅附加操作员原样提供的促销事实。
        @agent.instructions
        def investigation_context(ctx: RunContext[AgentDependencies]) -> str:
            # Inspect the same visible values before adding labels such as
            # "Investigation goal:"; a safe complete concept question stays intact.
            payload = ctx.deps.workspace.context_payload()
            for fact in payload["facts"]:
                ctx.deps.guardrail.check_observation(fact.pop("observation"))
            ctx.deps.guardrail.check(payload)
            business_now = datetime.now(timezone(timedelta(hours=8))).isoformat(timespec="minutes")
            context = f"Current business time (Asia/Shanghai): {business_now}\n"
            if ctx.deps.proposal_context is None:
                return context + ctx.deps.workspace.context_text()
            workspace = ctx.deps.workspace
            context += (
                f"Goal: {workspace.goal}\nScope: {workspace.scope or 'overall'}\n"
                "本轮已授权生成结构化提案供查看，未授权创建草稿。"
                "先 preview_audience，通过后必须调用 persist_campaign_proposal 保存一次，"
                "仅用本轮最新证据，简述方案。\n"
            )
            for item in workspace.evidence[-3:]:
                if item.scope_version == workspace.scope_version:
                    context += f"{item.id}: {item.observation}\n"
            for preview in reversed(workspace.evidence):
                if (
                    preview.scope_version == workspace.scope_version
                    and preview.tool_name == "preview_audience"
                    and "audience" in preview.query
                ):
                    audience = RecallAudience.model_validate(preview.query["audience"])
                    ctx.deps.guardrail.check(audience)
                    context += f"Last preview rules: {audience.model_dump_json(by_alias=True)}\n"
                    break
            for prior in reversed(workspace.proposals):
                if (
                    prior.scope_version == ctx.deps.workspace.scope_version
                    and prior.owner_id == ctx.deps.proposal_context.owner_id
                    and prior.status == "GENERATED"
                ):
                    plan = prior.proposal.model_dump(
                        mode="json",
                        by_alias=True,
                        exclude={"rationale", "supporting_evidence_ids", "promotion_facts"},
                    )
                    ctx.deps.guardrail.check(plan)
                    context += f"\nLast saved proposal settings (reference only): {plan}"
                    break
            ctx.deps.guardrail.check(ctx.deps.proposal_context.promotion_facts)
            context += "\nOperator-authorized promotion facts (do not add or replace): " + str(
                [
                    item.model_dump(mode="json", by_alias=True)
                    for item in ctx.deps.proposal_context.promotion_facts
                ]
            )
            return context

        @agent.tool
        async def query_metric(
            ctx: RunContext[AgentDependencies], request: QueryMetricArgs
        ) -> ToolObservation:
            """Query one authoritative campaign metric over a bounded period."""
            await ctx.deps.workspace.record_tool("query_metric")
            try:
                response = await ctx.deps.pulseflow.query_metric(request)
                return await self._save(
                    ctx, "query_metric", request, response, query_observation(response)
                )
            except ToolClientError as error:
                return ToolObservation(evidence_id=None, observation=error.code)

        @agent.tool
        async def compare_metric(
            ctx: RunContext[AgentDependencies], request: CompareMetricArgs
        ) -> ToolObservation:
            """Compare one metric across two periods; Java computes both deltas."""
            await ctx.deps.workspace.record_tool("compare_metric")
            try:
                response = await ctx.deps.pulseflow.compare_metric(request)
                return await self._save(
                    ctx, "compare_metric", request, response, compare_observation(response)
                )
            except ToolClientError as error:
                return ToolObservation(evidence_id=None, observation=error.code)

        @agent.tool
        async def breakdown_metric(
            ctx: RunContext[AgentDependencies], request: BreakdownMetricArgs
        ) -> ToolObservation:
            """Break one metric down by campaign, channel, or day."""
            await ctx.deps.workspace.record_tool("breakdown_metric")
            try:
                response = await ctx.deps.pulseflow.breakdown_metric(request)
                return await self._save(
                    ctx, "breakdown_metric", request, response, query_observation(response)
                )
            except ToolClientError as error:
                return ToolObservation(evidence_id=None, observation=error.code)

        @agent.tool
        async def lookup_campaign(
            ctx: RunContext[AgentDependencies], request: CampaignLookupArgs
        ) -> ToolObservation:
            """Locate a campaign or draft and read approval, execution status and timing."""
            ctx.deps.guardrail.check(request.name)
            await ctx.deps.workspace.record_tool("lookup_campaign")
            try:
                response = await ctx.deps.pulseflow.lookup_campaign(request)
                return await self._save(
                    ctx, "lookup_campaign", request, response, lookup_observation(response)
                )
            except ToolClientError as error:
                return ToolObservation(evidence_id=None, observation=error.code)

        @agent.tool
        async def get_campaign_performance(
            ctx: RunContext[AgentDependencies], campaign_id: int
        ) -> ToolObservation:
            """Read total tasks, unique people and records. No linked funnel or causal proof."""
            await ctx.deps.workspace.record_tool("get_campaign_performance")
            try:
                response: PerformanceResponse = await ctx.deps.pulseflow.get_campaign_performance(
                    campaign_id
                )
                query = CampaignPerformanceArgs(campaign_id=campaign_id)
                evidence = await self._save(
                    ctx,
                    "get_campaign_performance",
                    query,
                    response,
                    performance_observation(response),
                )
                return evidence
            except ToolClientError as error:
                return ToolObservation(evidence_id=None, observation=error.code)

        @agent.tool
        async def get_attribution_breakdown(
            ctx: RunContext[AgentDependencies], request: AttributionArgs
        ) -> ToolObservation:
            """Get aggregate attributed conversions by a supported dimension."""
            await ctx.deps.workspace.record_tool("get_attribution_breakdown")
            try:
                response = await ctx.deps.pulseflow.get_attribution_breakdown(request)
                return await self._save(
                    ctx,
                    "get_attribution_breakdown",
                    request,
                    response,
                    attribution_observation(response),
                )
            except ToolClientError as error:
                return ToolObservation(evidence_id=None, observation=error.code)

        @agent.tool
        async def preview_audience(
            ctx: RunContext[AgentDependencies], request: PreviewAudienceArgs
        ) -> ToolObservation:
            """Validate a Campaign DSL and preview only its aggregate audience size."""
            ctx.deps.guardrail.check(request.dsl)
            await ctx.deps.workspace.record_tool("preview_audience")
            try:
                response = await ctx.deps.pulseflow.preview_audience(request)
                return await self._save(
                    ctx, "preview_audience", request, response, audience_observation(response)
                )
            except ToolClientError as error:
                return ToolObservation(evidence_id=None, observation=error.code)

        @agent.tool
        async def propose_hypothesis(
            ctx: RunContext[AgentDependencies],
            statement: str,
            supporting_evidence_ids: list[str],
            contradicting_evidence_ids: list[str],
            reason: str | None = None,
        ) -> Hypothesis:
            """Add a tentative hypothesis linked only to existing business Evidence."""
            await ctx.deps.workspace.record_tool("propose_hypothesis")
            ctx.deps.guardrail.check([statement, reason])
            try:
                return await ctx.deps.workspace.propose_hypothesis(
                    statement, supporting_evidence_ids, contradicting_evidence_ids, reason
                )
            except ValueError:
                raise ModelRetry("Hypothesis evidence must exist in the current scope.") from None

        @agent.tool
        async def update_hypothesis(
            ctx: RunContext[AgentDependencies],
            hypothesis_id: str,
            status: HypothesisStatus,
            supporting_evidence_ids: list[str],
            contradicting_evidence_ids: list[str],
            reason: str,
            confidence: Literal["low", "medium", "high"] | None = None,
        ) -> Hypothesis:
            """Strengthen, weaken or reject a hypothesis using current Evidence."""
            await ctx.deps.workspace.record_tool("update_hypothesis")
            ctx.deps.guardrail.check(reason)
            try:
                updated = await ctx.deps.workspace.update_hypothesis(
                    hypothesis_id,
                    status,
                    supporting_evidence_ids,
                    contradicting_evidence_ids,
                    reason,
                    confidence,
                )
                ctx.deps.guardrail.check([updated.statement, updated.reason])
                return updated
            except ValueError:
                raise ModelRetry("Hypothesis or Evidence is not in the current scope.") from None

        @agent.tool
        async def list_hypotheses(ctx: RunContext[AgentDependencies]) -> list[Hypothesis]:
            """List hypotheses already recorded in this Investigation Workspace."""
            await ctx.deps.workspace.record_tool("list_hypotheses")
            ctx.deps.guardrail.check(
                [
                    text
                    for item in ctx.deps.workspace.hypotheses
                    for text in (item.statement, item.reason)
                    if text is not None
                ]
            )
            return ctx.deps.workspace.hypotheses

        @agent.tool
        async def update_scope(ctx: RunContext[AgentDependencies], description: str) -> str:
            """Apply a user-requested investigation scope change within the same ID."""
            await ctx.deps.workspace.record_tool("update_scope")
            ctx.deps.guardrail.check(description)
            try:
                version = await ctx.deps.workspace.change_scope(description)
            except ValueError:
                raise ModelRetry("Scope must be a nonempty user-requested description.") from None
            return f"scopeVersion={version}; previous scoped evidence is historical background"

        # 仅在调查 ID 匹配、已有当前证据且本轮尚未生成提案时公开提案保存工具，
        # 否则返回 None 隐藏工具。
        async def prepare_proposal(
            ctx: RunContext[AgentDependencies], definition: ToolDefinition
        ) -> ToolDefinition | None:
            authorization = ctx.deps.proposal_context
            if (
                authorization is None
                or ctx.deps.proposal_created
                or authorization.investigation_id != ctx.deps.workspace.id
                or not ctx.deps.workspace.evidence_ids
            ):
                return None
            return definition

        @agent.tool(prepare=prepare_proposal, sequential=True)
        async def persist_campaign_proposal(
            ctx: RunContext[AgentDependencies], proposal: CampaignProposal
        ) -> str:
            """Persist one evidence-backed proposal; Java handles draft creation later."""
            authorization = ctx.deps.proposal_context
            if (
                authorization is None
                or ctx.deps.proposal_created
                or authorization.investigation_id != ctx.deps.workspace.id
            ):
                raise ModelRetry("This run cannot persist a proposal.")
            if not set(proposal.supporting_evidence_ids).issubset(ctx.deps.workspace.evidence_ids):
                raise ModelRetry("Proposal evidence must exist in the current investigation scope.")
            if proposal.promotion_facts != authorization.promotion_facts:
                raise ModelRetry("Use only the exact operator-authorized promotion facts, or none.")
            ctx.deps.guardrail.check(proposal)
            await ctx.deps.workspace.record_tool("persist_campaign_proposal")
            record = await ctx.deps.workspace.add_proposal(proposal, authorization.owner_id)
            ctx.deps.proposal_created = True
            return (
                f"Saved successfully: proposalId={record.id}; status=GENERATED. "
                "The one-use save tool is now hidden. Report the saved proposal, no draft."
            )

        # 校验诊断与 finding 只引用当前证据且引用完整；已诊断必须有证据，
        # 证据不足必须低置信度并列出未决问题。
        @agent.output_validator
        def validate_diagnosis(ctx: RunContext[AgentDependencies], output: Diagnosis) -> Diagnosis:
            known = ctx.deps.workspace.evidence_ids
            references = set(output.evidence_ids)
            for finding in output.findings:
                references.update(finding.evidence_ids)
                if not set(finding.evidence_ids).issubset(set(output.evidence_ids)):
                    self.telemetry.metrics.reference_check(False)
                    raise ModelRetry("Finding evidence must also be listed in evidence_ids.")
            if not references.issubset(known):
                self.telemetry.metrics.reference_check(False)
                raise ModelRetry("Cite only evidence IDs returned by tools in this investigation.")
            if output.status == "DIAGNOSED" and not references:
                self.telemetry.metrics.reference_check(False)
                raise ModelRetry("A diagnosis requires business evidence.")
            if output.status == "INSUFFICIENT_EVIDENCE" and (
                output.confidence != "low" or not output.unresolved_questions
            ):
                raise ModelRetry(
                    "Insufficient evidence requires low confidence and open questions."
                )
            self.telemetry.metrics.reference_check(True)
            return output

    # 对输入和输出执行 PII 检查，在调用与 token 预算内运行调查；维护工作区和质量指标，
    # 并将取消、超预算及失败保存为对应终态。
    async def run(
        self,
        prompt: str,
        operator_context: OperatorContext | None = None,
        workspace_factory: Callable[[str], Awaitable[InvestigationWorkspace]] | None = None,
        proposal_context: ProposalContext | None = None,
    ) -> InvestigationResult:
        try:
            self._guardrail.check(prompt)
        except PiiBlockedError:
            self.telemetry.metrics.record_status("PII_BLOCKED")
            raise
        workspace = (
            await workspace_factory(prompt)
            if workspace_factory is not None
            else InvestigationWorkspace(goal=prompt)
        )
        await workspace.add_message("USER", prompt)
        deps = AgentDependencies(
            self._pulseflow,
            workspace,
            operator_context,
            self._guardrail,
            proposal_context=proposal_context,
        )
        usage = RunUsage()
        cost: float | None = None
        with trace.get_tracer(
            __name__, tracer_provider=self.telemetry.provider
        ).start_as_current_span(
            "agent.investigation", record_exception=False, set_status_on_exception=False
        ) as span:
            span.set_attribute(
                "agent.model_provider", "test" if self._settings.is_test_model else "openai"
            )
            span.set_attribute("agent.sop.digest", SOP_DIGEST)
            span.set_attribute("investigation.id", workspace.id or "ephemeral")
            try:
                result = await self._agent.run(
                    prompt,
                    deps=deps,
                    usage=usage,
                    usage_limits=create_usage_limits(self._settings),
                    model_settings={"timeout": 20.0, "max_tokens": 2000},
                )
                diagnosis = result.output
                try:
                    costs = [
                        message.cost().total_price
                        for message in result.new_messages()
                        if isinstance(message, ModelResponse)
                    ]
                    cost = float(sum(costs)) if costs else None
                except Exception:
                    cost = None  # unknown provider pricing is not zero cost
                status: Literal["COMPLETED", "INSUFFICIENT_EVIDENCE", "BUDGET_EXHAUSTED"] = (
                    "COMPLETED" if diagnosis.status == "DIAGNOSED" else "INSUFFICIENT_EVIDENCE"
                )
            except UsageLimitExceeded:
                diagnosis = Diagnosis(
                    status="INSUFFICIENT_EVIDENCE",
                    summary="Investigation stopped at its usage budget.",
                    findings=[],
                    evidence_ids=sorted(workspace.evidence_ids),
                    unresolved_questions=[
                        "Which additional business facts would resolve the question?"
                    ],
                    confidence="low",
                    recommended_next_action=None,
                )
                status = "BUDGET_EXHAUSTED"
            except CancelledError:
                cancelled = Diagnosis(
                    status="INSUFFICIENT_EVIDENCE",
                    summary="Investigation cancelled.",
                    findings=[],
                    evidence_ids=[],
                    unresolved_questions=["The investigation was cancelled before completion."],
                    confidence="low",
                    recommended_next_action=None,
                )
                await shield(workspace.finish("CANCELLED", cancelled))
                self.telemetry.metrics.record_status("CANCELLED", usage)
                raise
            except Exception as error:
                failure = Diagnosis(
                    status="INSUFFICIENT_EVIDENCE",
                    summary="Investigation failed.",
                    findings=[],
                    evidence_ids=[],
                    unresolved_questions=["The investigation did not complete."],
                    confidence="low",
                    recommended_next_action=None,
                )
                await workspace.finish("FAILED", failure)
                self.telemetry.metrics.record_status(
                    "PII_BLOCKED" if isinstance(error, PiiBlockedError) else "FAILED", usage
                )
                raise
            try:
                self._guardrail.check(
                    {
                        "summary": diagnosis.summary,
                        "findings": [finding.claim for finding in diagnosis.findings],
                        "unresolved": diagnosis.unresolved_questions,
                        "recommendedAction": diagnosis.recommended_next_action,
                    }
                )
            except Exception as error:
                failure = Diagnosis(
                    status="INSUFFICIENT_EVIDENCE",
                    summary="Final output blocked.",
                    findings=[],
                    evidence_ids=[],
                    unresolved_questions=["The final output did not pass safety checks."],
                    confidence="low",
                    recommended_next_action=None,
                )
                await workspace.finish("FAILED", failure)
                self.telemetry.metrics.record_status(
                    "PII_BLOCKED" if isinstance(error, PiiBlockedError) else "FAILED", usage
                )
                raise
            await workspace.finish(status, diagnosis)
            self.telemetry.metrics.record_status(status, usage, cost)
            span.set_attributes(
                {"agent.request_count": usage.requests, "agent.tool_call_count": usage.tool_calls}
            )
            return InvestigationResult(
                diagnosis=diagnosis,
                evidence=workspace.evidence,
                tool_trajectory=workspace.tool_trajectory,
                investigation_id=workspace.id,
                hypotheses=workspace.hypotheses,
                proposals=workspace.proposals,
            )
