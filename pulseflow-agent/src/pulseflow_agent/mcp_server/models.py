"""Wire projections shared with Java. The MCP write schema exposes no authority fields."""

from typing import Annotated, Literal, Self
from uuid import UUID

from pydantic import AwareDatetime, Field, model_validator

from pulseflow_agent.domain.contracts import (
    AttributionResponse,
    AudienceResponse,
    CampaignDsl,
    CampaignLookupResponse,
    CampaignPerformanceArgs,
    CampaignSchedule,
    ExecutionWindowState,
    FrequencyCap,
    PerformanceResponse,
    PromotionFact,
    RecallAudience,
    TimeRange,
    WireModel,
)

ObjectId = Annotated[int, Field(gt=0, le=2**63 - 1)]
DraftStatus = Literal[
    "GENERATED", "VALIDATED", "NEEDS_CONFIRMATION", "INVALID", "CONFIRMED", "EXPIRED"
]
Approval = Literal["PENDING", "APPROVED", "REJECTED"]
Status = Literal["DRAFT", "ACTIVE", "PAUSED", "CLOSED", "CANCELLED"]
Execution = Literal["PENDING", "RUNNING", "DONE", "FAILED"]
REMINDER = "澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。"
ALTERNATIVE = "欢迎回到澄露护肤，探索适合你的日常护理方案。"


class EstimateArgs(WireModel):
    audience: RecallAudience


class Estimate(AudienceResponse):
    audience: RecallAudience
    as_of: AwareDatetime
    scope: str = (
        "启用账号，近7/30个自然日含今天。扫描达到50000人时截断，人数未知。"
        "执行时仍须复核资格、拒收与频控，预估不等于成功发送。"
    )


class Lookup(CampaignLookupResponse):
    match: Literal["NO_MATCH", "UNIQUE", "MULTIPLE"]


class Schedule(CampaignSchedule):
    send_at: str = Field(pattern=r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\+08:00$")
    timezone: Literal["Asia/Shanghai"]


class Frequency(FrequencyCap):
    window_hours: Literal[24, 168]


class DraftDsl(CampaignDsl):
    channel: Literal["IN_APP"]
    message_content: str = Field(min_length=1, max_length=256)
    schedule: Schedule
    frequency_cap: Frequency
    promotion_facts: list[PromotionFact] = Field(default_factory=list, max_length=0)


class DraftArgs(WireModel):
    request_id: UUID
    dsl: DraftDsl
    draft_id: ObjectId | None = None
    expected_revision: int | None = Field(default=None, gt=0, le=2**31 - 1)

    @model_validator(mode="after")
    def check_draft(self) -> Self:
        if (self.draft_id is None) != (self.expected_revision is None):
            raise ValueError("draftId and expectedRevision must be provided together")
        if self.dsl.message_content not in (REMINDER, ALTERNATIVE):
            raise ValueError("unapproved reminder")
        return self


class Receipt(WireModel):
    draft_id: ObjectId
    root_id: ObjectId
    revision: int = Field(ge=1)
    draft_status: DraftStatus
    estimated_audience_count: int | None = Field(default=None, ge=0, le=50_000)
    preview_at: AwareDatetime | None = None
    idempotent: bool
    campaign_id: ObjectId | None = None


class DraftResult(Receipt):
    request_id: UUID
    frequency_summary: str
    next_step: str


class StatusArgs(WireModel):
    object_type: Literal["DRAFT", "CAMPAIGN", "REQUEST"]
    object_id: ObjectId | UUID

    @model_validator(mode="after")
    def check_id(self) -> Self:
        if (self.object_type == "REQUEST") != isinstance(self.object_id, UUID):
            raise ValueError("REQUEST needs UUID. DRAFT and CAMPAIGN need positive numbers.")
        return self


class CampaignState(WireModel):
    draft_id: ObjectId | None = None
    root_id: ObjectId | None = None
    revision: int | None = Field(default=None, ge=1)
    latest: bool
    latest_draft_id: ObjectId | None = None
    draft_status: DraftStatus | None = None
    campaign_id: ObjectId | None = None
    execution_id: ObjectId | None = None
    name: str = Field(min_length=1, max_length=128)
    campaign_status: Status | None = None
    approval_status: Approval | None = None
    execution_status: Execution | None = None
    scheduled_at: AwareDatetime | None = None
    execution_deadline: AwareDatetime | None = None
    execution_window_state: ExecutionWindowState | None = None
    user_daily_limit: int | None = None
    campaign_weekly_limit: int | None = None
    review_reason: Literal["REASON_WITHHELD"] | None = None


class StatusResult(CampaignState):
    next_step: str


class ReviewArgs(CampaignPerformanceArgs):
    campaign_id: ObjectId
    time_range: TimeRange | None = None


class Review(PerformanceResponse):
    status: Status | None = None
    approval_status: Approval | None = None
    execution_status: Execution | None = None
    attribution: AttributionResponse | None = None
