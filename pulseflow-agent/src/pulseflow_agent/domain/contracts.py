"""Typed contract matching Java's aggregate-only internal tool API."""

import re
from datetime import date, datetime, timedelta
from decimal import Decimal
from enum import StrEnum
from typing import Any, Literal
from uuid import UUID

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, field_validator, model_validator
from pydantic.alias_generators import to_camel


class UnsafeToolValueError(Exception):
    """A value cannot belong to the aggregate Java tool contract."""


class WireModel(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, extra="forbid")

    # 限制返回维度值仅为允许的渠道、归因模型、正数 Campaign ID 或规范日期，拒绝潜在非聚合文本。
    @field_validator("dimensions", check_fields=False)
    @classmethod
    def aggregate_dimension_values(cls, values: Any) -> Any:
        if isinstance(values, dict):
            for dimension, value in values.items():
                if value is None:
                    continue
                valid = False
                if dimension == "CHANNEL":
                    valid = value in {"IN_APP", "PUSH", "EMAIL"}
                elif dimension == "MODEL":
                    valid = value == "CLICK_LAST_TOUCH"
                elif dimension == "CAMPAIGN":
                    valid = (
                        value.isascii()
                        and value.isdecimal()
                        and len(value) <= 19
                        and int(value) > 0
                    )
                elif dimension == "DAY":
                    try:
                        valid = date.fromisoformat(value).isoformat() == value
                    except ValueError:
                        pass
                if not valid:
                    raise UnsafeToolValueError("blocked_tool_value")
        return values


class Metric(StrEnum):
    SENT = "SENT"
    DELIVERED = "DELIVERED"
    CLICKS = "CLICKS"
    CONVERSIONS = "CONVERSIONS"
    CTR = "CTR"
    CONVERSION_RATE = "CONVERSION_RATE"
    ATTRIBUTED_CONVERSIONS = "ATTRIBUTED_CONVERSIONS"


class Dimension(StrEnum):
    CAMPAIGN = "CAMPAIGN"
    CHANNEL = "CHANNEL"
    DAY = "DAY"


class AttributionDimension(StrEnum):
    CAMPAIGN = "CAMPAIGN"
    CHANNEL = "CHANNEL"
    DAY = "DAY"
    MODEL = "MODEL"


class FilterField(StrEnum):
    CAMPAIGN_ID = "CAMPAIGN_ID"
    CHANNEL = "CHANNEL"


class Operator(StrEnum):
    EQ = "EQ"
    IN = "IN"


class TimeRange(WireModel):
    from_inclusive: AwareDatetime
    to_exclusive: AwareDatetime

    # 要求左闭右开时间范围长度大于零且不超过 31 天；成功返回当前 TimeRange。
    @model_validator(mode="after")
    def bound_window(self) -> "TimeRange":
        duration = self.to_exclusive - self.from_inclusive
        if duration <= timedelta(0) or duration > timedelta(days=31):
            raise ValueError("time range must be positive and at most 31 days")
        return self


class MetricFilter(WireModel):
    field: FilterField
    operator: Operator
    values: list[str] = Field(min_length=1, max_length=10)

    # 校验过滤值非空、EQ 只有一个值、Campaign ID 为正数且渠道属于白名单；成功返回当前过滤器。
    @model_validator(mode="after")
    def valid_values(self) -> "MetricFilter":
        if self.operator == Operator.EQ and len(self.values) != 1:
            raise ValueError("EQ needs one value")
        if any(not value.strip() for value in self.values):
            raise ValueError("filter values cannot be blank")
        if self.field == FilterField.CAMPAIGN_ID:
            if any(not value.isdecimal() or int(value) <= 0 for value in self.values):
                raise ValueError("campaign ID must be positive")
        elif any(value not in {"IN_APP", "PUSH", "EMAIL"} for value in self.values):
            raise ValueError("unsupported channel")
        return self


class QueryMetricArgs(WireModel):
    metric: Metric
    time_range: TimeRange
    filters: list[MetricFilter] = Field(default_factory=list, max_length=2)
    dimensions: list[Dimension] = Field(default_factory=list, max_length=1)
    row_limit: int = Field(default=20, ge=1, le=20)


class CompareMetricArgs(WireModel):
    metric: Metric
    current_period: TimeRange
    baseline_period: TimeRange
    filters: list[MetricFilter] = Field(default_factory=list, max_length=2)
    dimensions: list[Dimension] = Field(default_factory=list, max_length=1)
    row_limit: int = Field(default=20, ge=1, le=20)

    # 拒绝跨窗口按 DAY 分组比较，避免不同日期桶被误认为可直接对齐。
    @model_validator(mode="after")
    def no_day_comparison(self) -> "CompareMetricArgs":
        if Dimension.DAY in self.dimensions:
            raise ValueError("DAY comparison is not supported")
        return self


class BreakdownMetricArgs(WireModel):
    metric: Metric
    time_range: TimeRange
    filters: list[MetricFilter] = Field(default_factory=list, max_length=2)
    dimension: Dimension
    row_limit: int = Field(default=20, ge=1, le=20)


class AttributionArgs(WireModel):
    time_range: TimeRange
    filters: list[MetricFilter] = Field(default_factory=list, max_length=2)
    dimension: AttributionDimension
    row_limit: int = Field(default=20, ge=1, le=20)


class AudienceCondition(WireModel):
    field: str = Field(min_length=1, max_length=64)
    operator: Literal["EQ", "NE", "GT", "GTE", "LT", "LTE"]
    value: str | int | float | bool
    value_type: Literal["INTEGER", "DECIMAL", "STRING", "BOOLEAN"]


class AudienceGroup(WireModel):
    logic: Literal["AND", "OR"]
    conditions: list[AudienceCondition] = Field(min_length=1, max_length=10)


class RecallCondition(WireModel):
    field: Literal["activeDays7d", "orderCount30d"]
    operator: Literal["EQ", "GT", "GTE", "LT", "LTE"]
    value: int = Field(strict=True, ge=0, le=7)
    value_type: Literal["INTEGER"]

    @model_validator(mode="after")
    def paid_orders(self) -> "RecallCondition":
        if self.field == "orderCount30d" and (self.operator != "EQ" or self.value != 0):
            raise ValueError("only zero paid orders is supported")
        return self


class RecallAudience(WireModel):
    logic: Literal["AND"]
    conditions: list[RecallCondition] = Field(min_length=1, max_length=10)


class CampaignSchedule(WireModel):
    type: Literal["ONCE"]
    send_at: str
    timezone: str


class FrequencyCap(WireModel):
    max_times: int = Field(gt=0)
    window_hours: int = Field(gt=0)


class PromotionFact(WireModel):
    type: str = Field(min_length=1, max_length=32)
    threshold: Decimal | None = Field(default=None, ge=0)
    discount: Decimal | None = Field(default=None, ge=0)
    rate: Decimal | None = Field(default=None, gt=0, le=1)
    valid_until: str | None = Field(default=None, max_length=64)
    description: str | None = Field(default=None, max_length=1000)


class CampaignDsl(WireModel):
    schema_version: Literal[1] = 1
    campaign_name: str = Field(min_length=1, max_length=128)
    objective: Literal["CONVERSION", "RETENTION", "ACTIVATION", "BRANDING"]
    audience: RecallAudience
    message_content: str | None = Field(default=None, max_length=256)
    channel: Literal["IN_APP", "PUSH", "EMAIL"]
    schedule: CampaignSchedule
    frequency_cap: FrequencyCap
    promotion_facts: list[PromotionFact] = Field(default_factory=list, max_length=10)


class PreviewAudienceArgs(WireModel):
    dsl: CampaignDsl


class CampaignPerformanceArgs(WireModel):
    campaign_id: int = Field(gt=0)


class CampaignLookupArgs(WireModel):
    campaign_id: int | None = Field(default=None, gt=0, le=2**63 - 1)
    draft_id: int | None = Field(default=None, gt=0, le=2**63 - 1)
    name: str | None = Field(default=None, min_length=1, max_length=128, pattern=r"^[^\r\n]+$")
    recent: Literal[True] | None = None

    @model_validator(mode="after")
    def exactly_one_selector(self) -> "CampaignLookupArgs":
        selectors = (self.campaign_id, self.draft_id, self.name, self.recent)
        if sum(v is not None for v in selectors) != 1:
            raise ValueError("Select by campaign ID, draft ID, exact name or recent.")
        if self.name is not None and not self.name.strip():
            raise ValueError("Campaign name required")
        return self


class ToolMetadata(WireModel):
    query_id: UUID
    generated_at: AwareDatetime
    data_version: str | None
    source: Literal[
        "campaign-facts",
        "campaign-summary",
        "attribution-record",
        "audience-preview",
        "campaign-draft",
        "campaign-lookup",
    ]
    warnings: list[
        Literal[
            "row_limit_reached",
            "zero_denominator_rate_is_zero",
            "baseline_zero",
            "summary_unavailable",
            "preview_warning",
            "preview_unavailable",
            "preview_truncated",
            "profile_stale",
            "validation_failed",
        ]
    ]

    # 仅接受约定的人群版本号或带版本号、时区时间的绩效版本，未知格式触发安全阻断；
    # None 保留为空。
    @field_validator("data_version")
    @classmethod
    def known_version_format(cls, value: str | None) -> str | None:
        if value is None:
            return value
        # Match Java AgentToolService/SqlAudiencePreviewService version formats.
        if len(value) > 64:
            raise UnsafeToolValueError("blocked_tool_value")
        if re.fullmatch(r"profile-v[0-9]+", value):
            return value
        if re.fullmatch(r"(?:profile|window)-[0-9]{8}-[0-9]{4}", value):
            try:
                datetime.strptime(value.split("-", 1)[1], "%Y%m%d-%H%M")
                return value
            except ValueError:
                raise UnsafeToolValueError("blocked_tool_value") from None
        if value.startswith("campaign-summary:"):
            suffix = value.removeprefix("campaign-summary:")
            if re.fullmatch(r"v[0-9]+", suffix):
                return value
            if not re.fullmatch(
                r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}"
                r"(?:\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})", suffix
            ):
                raise UnsafeToolValueError("blocked_tool_value")
            try:
                parsed = datetime.fromisoformat(suffix.replace("Z", "+00:00"))
                if parsed.tzinfo is not None:
                    return value
            except ValueError:
                pass
        raise UnsafeToolValueError("blocked_tool_value")


class MetricRow(WireModel):
    dimensions: dict[Dimension, str | None]
    value: Decimal
    sample_size: int = Field(ge=0)


class QueryResponse(WireModel):
    metadata: ToolMetadata
    metric: Metric
    time_range: TimeRange
    dimensions: list[Dimension]
    rows: list[MetricRow] = Field(max_length=100)
    sample_size: int = Field(ge=0)


class CompareRow(WireModel):
    dimensions: dict[Dimension, str | None]
    current: Decimal
    baseline: Decimal
    absolute_delta: Decimal
    relative_delta: Decimal | None
    current_sample_size: int = Field(ge=0)
    baseline_sample_size: int = Field(ge=0)


class CompareResponse(WireModel):
    metadata: ToolMetadata
    metric: Metric
    current_period: TimeRange
    baseline_period: TimeRange
    dimensions: list[Dimension]
    rows: list[CompareRow] = Field(max_length=100)
    sample_size: int = Field(ge=0)


ExecutionWindowState = Literal["BEFORE_START", "IN_WINDOW", "ELAPSED"]


class CampaignCandidate(WireModel):
    campaign_id: int | None = Field(default=None, gt=0)
    draft_id: int | None = Field(default=None, gt=0)
    name: str = Field(min_length=1, max_length=128, pattern=r"^[^\r\n]+$")
    channel: Literal["IN_APP", "PUSH", "EMAIL"]
    scheduled_at: AwareDatetime | None = None
    status: str = Field(pattern=r"^[A-Z_]{1,32}$")
    approval_status: str | None = Field(default=None, pattern=r"^[A-Z_]{1,32}$")
    revision: int | None = Field(default=None, ge=1)
    execution_status: str | None = Field(default=None, pattern=r"^[A-Z_]{1,32}$")
    execution_deadline: AwareDatetime | None = None
    execution_window_state: ExecutionWindowState | None = None


class CampaignLookupResponse(WireModel):
    metadata: ToolMetadata
    candidates: list[CampaignCandidate] = Field(max_length=5)


class PerformanceResponse(WireModel):
    metadata: ToolMetadata
    campaign_id: int = Field(gt=0)
    available: bool
    target_audience_count: int | None
    sent_count: int | None
    delivered_count: int | None
    clicked_count: int | None
    converted_count: int | None
    delivery_rate: Decimal | None
    click_rate: Decimal | None
    conversion_rate: Decimal | None
    calculated_at: AwareDatetime | None
    estimated_audience_count: int | None = Field(default=None, ge=0)
    preview_at: AwareDatetime | None = None
    execution_status: str | None = Field(default=None, pattern=r"^[A-Z_]{1,32}$")
    approval_status: str | None = Field(default=None, pattern=r"^[A-Z_]{1,32}$")
    attributed_conversions: int | None = Field(default=None, ge=0)
    task_count: int | None = Field(default=None, ge=0)
    status: str | None = Field(default=None, pattern=r"^[A-Z_]{1,32}$")
    maturity: Literal["PROVISIONAL"] = "PROVISIONAL"


class AttributionRow(WireModel):
    dimensions: dict[AttributionDimension, str | None]
    attribution_count: int = Field(ge=0)
    unique_converters: int = Field(ge=0)


class AttributionResponse(WireModel):
    metadata: ToolMetadata
    time_range: TimeRange
    dimension: AttributionDimension
    rows: list[AttributionRow] = Field(max_length=100)


class AudienceValidation(WireModel):
    valid: bool
    needs_confirmation: bool
    errors: list[Literal["invalid_campaign_dsl"]]
    missing_fields: list[Literal["promotionFacts", "schedule.sendAt", "messageContent"]]


class AudienceResponse(WireModel):
    metadata: ToolMetadata
    estimated_count: int | None = Field(strict=True, ge=0, le=50_000)
    validation: AudienceValidation

    @model_validator(mode="after")
    def check_preview(self) -> "AudienceResponse":
        if self.metadata.source != "audience-preview":
            raise ValueError("unexpected preview source")
        failed = {"preview_unavailable", "preview_truncated", "validation_failed", "profile_stale"}
        if self.estimated_count is not None and (
            not self.metadata.data_version
            or self.metadata.data_version.startswith("campaign-summary:")
            or failed.intersection(self.metadata.warnings)
            or self.validation.errors
        ):
            raise ValueError("inconsistent estimate")
        return self


ToolResponse = (
    QueryResponse | CompareResponse | PerformanceResponse | AttributionResponse | AudienceResponse
    | CampaignLookupResponse
)


def safe_query(args: WireModel) -> dict[str, Any]:
    """Store only typed aggregate selectors, never a full free-text Campaign DSL."""
    if isinstance(args, CampaignLookupArgs) and args.name is not None:
        return {"exactNameLookup": True}
    if isinstance(args, PreviewAudienceArgs):
        return {
            "audience": args.dsl.audience.model_dump(mode="json", by_alias=True),
            "channel": args.dsl.channel,
            "objective": args.dsl.objective,
        }
    return args.model_dump(mode="json", by_alias=True)
