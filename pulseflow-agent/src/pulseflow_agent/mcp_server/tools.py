"""Restricted operations over the same typed Java client used by the workspace."""

import re
from datetime import datetime, timedelta, timezone
from typing import get_args

from pulseflow_agent.clients.pulseflow_api import (
    ExternalEndpoint,
    PulseFlowApiClient,
    ToolClientError,
)
from pulseflow_agent.domain.contracts import (
    AttributionArgs,
    AttributionDimension,
    BreakdownMetricArgs,
    CampaignDsl,
    CampaignLookupArgs,
    CampaignSchedule,
    CompareMetricArgs,
    CompareResponse,
    FilterField,
    FrequencyCap,
    MetricFilter,
    Operator,
    PreviewAudienceArgs,
    QueryMetricArgs,
    QueryResponse,
    TimeRange,
    UnsafeToolValueError,
    WireModel,
)
from pulseflow_agent.security.pii_guardrail import PiiGuardrail

from .models import (
    REMINDER,
    Approval,
    CampaignState,
    DraftArgs,
    DraftResult,
    Estimate,
    EstimateArgs,
    Execution,
    Lookup,
    Receipt,
    Review,
    ReviewArgs,
    Status,
    StatusArgs,
    StatusResult,
)

SHANGHAI = timezone(timedelta(hours=8))


def check_name(name: str, guard: PiiGuardrail) -> None:
    guard.check(name)
    if (
        not re.fullmatch(r"[\u4e00-\u9fffA-Za-z0-9 ·_()（）【】\-]+", name)
        or sum(ch.isdigit() for ch in name) >= 7
        or re.search(
            r"姓名|住址|地址|收件人|收货人|联系人|手机号|电话|邮箱|身份证|银行卡|用户名|"
            r"用户编号|用户ID|密码|密钥",
            re.sub(r"[ ·_()（）【】-]", "", name),
            re.I,
        )
        or not name.strip()
    ):
        raise UnsafeToolValueError()


def check_period(period: TimeRange) -> None:
    if any(
        t.utcoffset() != timedelta(hours=8) for t in (period.from_inclusive, period.to_exclusive)
    ):
        raise ValueError("use Shanghai +08:00")


def next_step(state: CampaignState) -> str:
    if not state.latest:
        return "此版本已被替代，请查询 latestDraftId。"
    if state.campaign_status == "CANCELLED":
        return "活动已取消，请在后台核对。"
    if state.campaign_status == "CLOSED":
        return "活动已关闭。请核对实际执行记录和累计绩效。"
    if state.approval_status == "REJECTED":
        return "已驳回，请在 PulseFlow 后台查看原因并修改。"
    if state.approval_status == "PENDING":
        return "等待另一位管理员在 PulseFlow 后台审批。"
    if state.execution_status == "DONE":
        return "执行批次已完成圈选。通过累计绩效核对触达结果，圈选完成不代表全部任务发送成功。"
    if state.execution_id or state.execution_status:
        return "已产生执行实例。请核对执行状态，通过累计绩效确认触达结果。"
    if state.campaign_status == "ACTIVE" and state.approval_status == "APPROVED":
        timing = {
            "BEFORE_START": "尚未到计划执行时间。",
            "IN_WINDOW": "已到计划执行时间，仍在执行窗口内。",
            "ELAPSED": "已超过执行窗口。",
        }.get(state.execution_window_state or "", "")
        return f"已批准并激活。{timing}尚无执行实例，未执行时不评价效果。"
    return "请运营在 PulseFlow 后台核对当前版本和审批流程。"


class MarketingClient(PulseFlowApiClient):
    async def run_tool(self, args: WireModel, guard: PiiGuardrail) -> WireModel:
        if not isinstance(self._external, ExternalEndpoint):
            raise ToolClientError("configuration_error")

        if isinstance(args, EstimateArgs):
            # Java validates a complete CampaignDsl even for a read-only preview.
            # Scheduling and copy here never enter a write or affect audience selection.
            now = datetime.now(SHANGHAI)
            dsl = CampaignDsl(
                campaign_name="召回预估",
                channel="IN_APP",
                objective="RETENTION",
                audience=args.audience,
                message_content=REMINDER,
                frequency_cap=FrequencyCap(max_times=1, window_hours=24),
                schedule=CampaignSchedule(
                    type="ONCE",
                    timezone="Asia/Shanghai",
                    send_at=(now + timedelta(days=1)).isoformat(timespec="seconds"),
                ),
            )
            preview = await self.preview_audience(PreviewAudienceArgs(dsl=dsl))
            return Estimate(
                **preview.model_dump(),
                audience=dsl.audience,
                as_of=preview.metadata.generated_at.astimezone(SHANGHAI),
            )

        if isinstance(args, DraftArgs):
            check_name(args.dsl.campaign_name, guard)
            guard.check(args.dsl.message_content)
            result = await self._request("POST", "/drafts", Receipt, args)
            if result.idempotent:
                step = "已重放原请求，未重复创建。请用 get_campaign 核对最新版本及审批状态。"
            else:
                if (
                    result.campaign_id is not None
                    or result.draft_status != "VALIDATED"
                    or not result.estimated_audience_count
                    or result.preview_at is None
                ):
                    raise ToolClientError("invalid_java_tool_response")
                step = "草稿已创建，尚未完成审批，不会自动发送。请在 PulseFlow 后台确认提交。"
            cap = args.dsl.frequency_cap
            daily = cap.max_times if cap.window_hours == 24 else 3
            per_campaign = cap.max_times if cap.window_hours == 168 else 1
            daily_limit = "一次" if daily == 1 else f" {daily} 次"
            frequency = (
                f"同一账号在上海自然日内跨活动最多{daily_limit}。"
                f"同一活动每账号最多 {per_campaign} 次，计数在每次新预占后续期 7 天。"
            )
            return DraftResult(
                **result.model_dump(),
                request_id=args.request_id,
                frequency_summary=frequency,
                next_step=step,
            )

        if isinstance(args, StatusArgs):
            state = await self._request("GET", "/status", CampaignState, args)
            if (
                (args.object_type == "CAMPAIGN" and args.object_id != state.campaign_id)
                or (args.object_type == "DRAFT" and args.object_id != state.draft_id)
                or (args.object_type == "REQUEST" and state.draft_id is None)
            ):
                raise ToolClientError("invalid_java_tool_response")
            check_name(state.name, guard)
            return StatusResult(**state.model_dump(), next_step=next_step(state))

        if isinstance(args, CampaignLookupArgs):
            if args.name:
                check_name(args.name, guard)
            lookup = await self.lookup_campaign(args)
            for item in lookup.candidates:
                check_name(item.name, guard)
                if (
                    item.status not in get_args(Status)
                    or item.approval_status not in (None, *get_args(Approval))
                    or item.execution_status not in (None, *get_args(Execution))
                ):
                    raise UnsafeToolValueError()
            count = len(lookup.candidates)
            return Lookup(
                **lookup.model_dump(),
                match=("NO_MATCH" if not count else "UNIQUE" if count == 1 else "MULTIPLE"),
            )

        if isinstance(args, ReviewArgs):
            return await self._review(args)

        metric: CompareResponse | QueryResponse
        if isinstance(args, CompareMetricArgs):
            check_period(args.current_period)
            check_period(args.baseline_period)
            comparison = await self.compare_metric(args)
            if any(row.baseline == 0 and row.relative_delta is not None for row in comparison.rows):
                raise ToolClientError("invalid_java_tool_response")
            metric = comparison
        elif isinstance(args, (QueryMetricArgs, BreakdownMetricArgs)):
            check_period(args.time_range)
            query = (
                await self.query_metric(args)
                if isinstance(args, QueryMetricArgs)
                else await self.breakdown_metric(args)
            )
            metric = query
        else:
            raise ToolClientError("unknown_tool")
        if (
            metric.metadata.source != "campaign-facts"
            or any(list(row.dimensions) != metric.dimensions for row in metric.rows)
            or (not metric.dimensions and len(metric.rows) != 1)
        ):
            raise ToolClientError("invalid_java_tool_response")
        return metric

    async def _review(self, args: ReviewArgs) -> Review:
        if args.time_range:
            check_period(args.time_range)
        summary = await self.get_campaign_performance(args.campaign_id)
        if summary.metadata.source != "campaign-summary":
            raise ToolClientError("invalid_java_tool_response")
        attribution = None
        if args.time_range:
            attribution = await self.get_attribution_breakdown(
                AttributionArgs(
                    time_range=args.time_range,
                    dimension=AttributionDimension.MODEL,
                    filters=[
                        MetricFilter(
                            field=FilterField.CAMPAIGN_ID,
                            operator=Operator.EQ,
                            values=[str(args.campaign_id)],
                        )
                    ],
                )
            )
            if attribution.metadata.source != "attribution-record" or any(
                list(row.dimensions) != [attribution.dimension] for row in attribution.rows
            ):
                raise ToolClientError("invalid_java_tool_response")
        return Review(**summary.model_dump(), attribution=attribution)
