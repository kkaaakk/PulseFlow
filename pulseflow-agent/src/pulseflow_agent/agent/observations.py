"""Verifiable descriptions derived from Java aggregate responses."""

from pulseflow_agent.domain.contracts import (
    AttributionResponse,
    AudienceResponse,
    CampaignLookupResponse,
    CompareResponse,
    PerformanceResponse,
    QueryResponse,
)


# 将聚合维度键值转换为紧凑文本，供模型读取分组含义。
def _dimensions(values: object) -> str:
    if not isinstance(values, dict) or not values:
        return "ALL"
    return ",".join(
        f"{key.value}={value if value is not None else 'NULL'}"
        for key, value in values.items()
    )


# 把 Java 指标行、样本量及警告整理为紧凑观察文本，不在 Python 重算指标。
def query_observation(response: QueryResponse) -> str:
    rows = "; ".join(
        f"{_dimensions(row.dimensions)} value={row.value} sampleSize={row.sample_size}"
        for row in response.rows
    )
    return f"{response.metric.value} rows={len(response.rows)}: {rows or 'NO_DATA'}"


# 呈现 Java 计算的当前值、基期值、绝对与相对变化，并保留样本量信息。
def compare_observation(response: CompareResponse) -> str:
    rows = "; ".join(
        f"{_dimensions(row.dimensions)} current={row.current} baseline={row.baseline} "
        f"absoluteDelta={row.absolute_delta} relativeDelta={row.relative_delta} "
        f"currentSampleSize={row.current_sample_size} baselineSampleSize={row.baseline_sample_size}"
        for row in response.rows
    )
    return f"{response.metric.value} comparison rows={len(response.rows)}: {rows or 'NO_DATA'}"


# 把 Campaign 绩效、初始预估与执行状态转换为文本，缺失快照时明确表达不可用。
def performance_observation(response: PerformanceResponse) -> str:
    if not response.available:
        return f"CAMPAIGN={response.campaign_id} summary=UNAVAILABLE"
    estimated = (
        "NA"
        if response.estimated_audience_count is None
        else str(response.estimated_audience_count)
    )
    preview_at = response.preview_at.isoformat() if response.preview_at else "NA"
    return (
        f"CAMPAIGN={response.campaign_id} status={response.status or 'NA'} "
        f"approvalStatus={response.approval_status or 'NA'} "
        f"executionStatus={response.execution_status or 'NA'} "
        f"maturity={response.maturity} estimatedAudience={estimated} previewAt={preview_at} "
        f"taskCount={response.task_count} sent={response.sent_count} "
        f"delivered={response.delivered_count} clicked={response.clicked_count} "
        f"converted={response.converted_count} "
        f"attributedRecords={response.attributed_conversions} "
        f"deliveryRate={response.delivery_rate} clickRate={response.click_rate} "
        f"conversionRate={response.conversion_rate} calculatedAt={response.calculated_at}"
    )


# 把活动定位候选转换为紧凑文本，保留数量与歧义信息供模型请用户选择。
def lookup_observation(response: CampaignLookupResponse) -> str:
    rows = "; ".join(
        f"campaignId={item.campaign_id} draftId={item.draft_id} name={item.name} "
        f"channel={item.channel} "
        f"scheduledAt={item.scheduled_at.isoformat() if item.scheduled_at else 'NA'} "
        "executionDeadline="
        f"{item.execution_deadline.isoformat() if item.execution_deadline else 'NA'} "
        f"status={item.status} approvalStatus={item.approval_status or 'NA'} "
        f"executionWindowState={item.execution_window_state or 'NA'} "
        f"revision={item.revision} executionStatus={item.execution_status or 'NA'}"
        for item in response.candidates
    )
    return f"candidates={len(response.candidates)}: {rows or 'NO_MATCH'}"


# 把按维度汇总的归因次数与去重转化用户数转换为观察文本。
def attribution_observation(response: AttributionResponse) -> str:
    rows = "; ".join(
        f"{_dimensions(row.dimensions)} attributionCount={row.attribution_count} "
        f"uniqueConverters={row.unique_converters}"
        for row in response.rows
    )
    return f"attribution rows={len(response.rows)}: {rows or 'NO_DATA'}"


# 呈现聚合人群规模、数据生成时间与 DSL 校验状态，保留预估不可用或截断的含义。
def audience_observation(response: AudienceResponse) -> str:
    count = "UNAVAILABLE" if response.estimated_count is None else str(response.estimated_count)
    warnings = ",".join(response.metadata.warnings) or "NONE"
    return (
        f"audience estimatedCount={count} dataVersion={response.metadata.data_version or 'NONE'} "
        f"warnings={warnings} validationValid={response.validation.valid} "
        f"needsConfirmation={response.validation.needs_confirmation} "
        f"missingFields={','.join(response.validation.missing_fields) or 'NONE'}"
    )
