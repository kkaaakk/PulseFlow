import type { CampaignState } from '@/types/api'
import { shanghaiTimestamp } from './format'

export const statusLabel: Record<string, string> = {
  ACTIVE: '已激活',
  RUNNING: '执行中',
  ACTIVATED: '已激活，尚未到执行时间',
  AWAITING: '执行窗口内，待调度',
  ELAPSED: '已过执行窗口，尚无执行实例',
  EXECUTION_PENDING: '已生成执行实例，待处理',
  REVIEW: '待审批',
  REJECTED: '已驳回',
  NOT_SUBMITTED: '待提交审批',
  FINISHED: '执行已结束',
  DELIVERING: '触达处理中',
  EXECUTION_FAILED: '执行异常',
  DRAFT: '草稿',
  PAUSED: '已暂停',
  CLOSED: '已关闭',
  PENDING: '待处理',
  PROCESSING: '处理中',
  SENT: '已发送',
  WAIT_RETRY: '等待重试',
  CANCELLED: '已取消',
  FAILED: '失败',
  PUBLISHED: '已发布',
  SUCCESS: '成功',
  VALIDATED: '已通过校验',
  NEEDS_CONFIRMATION: '待补充确认',
  INVALID: '校验未通过',
  CONFIRMED: '已确认',
  EXPIRED: '已过期',
}

/**
 * 将业务状态映射为标签语义色，未知或空状态使用 neutral。
 */
export const statusTone = (status?: string): 'success' | 'warning' | 'danger' | 'info' | 'neutral' => {
  switch (status) {
    case 'ACTIVE':
    case 'RUNNING':
    case 'SENT':
    case 'PUBLISHED':
    case 'SUCCESS':
    case 'VALIDATED':
    case 'CONFIRMED':
      return 'success'
    case 'REVIEW':
    case 'AWAITING':
    case 'EXECUTION_PENDING':
    case 'NOT_SUBMITTED':
    case 'PROCESSING':
    case 'PENDING':
    case 'WAIT_RETRY':
    case 'NEEDS_CONFIRMATION':
      return 'warning'
    case 'FAILED':
    case 'REJECTED':
    case 'EXECUTION_FAILED':
    case 'ELAPSED':
    case 'INVALID':
      return 'danger'
    case 'ACTIVATED':
    case 'DELIVERING':
    case 'PAUSED':
      return 'info'
    default:
      return 'neutral'
  }
}

/**
 * 查找状态的中文名称，未知状态保留原值，空状态显示缺失占位符。
 */
export const getStatusLabel = (status?: string) => (status ? statusLabel[status] ?? status : '—')

/** Selection batches and delivery tasks have different lifecycles. A clock cannot prove a send. */
export const campaignState = (c: CampaignState, now = Date.now()) => {
  if (c.status === 'DRAFT') {
    if (c.approvalStatus === 'PENDING') return 'REVIEW'
    if (c.approvalStatus === 'REJECTED') return 'REJECTED'
    return 'NOT_SUBMITTED'
  }
  if (c.status !== 'ACTIVE' || c.triggerType !== 'SCHEDULED') return c.status
  const progress = c.progress
  if (!progress) return 'ACTIVE'
  if (progress.executionStatus === 'FAILED') return 'EXECUTION_FAILED'
  if (progress.executionStatus === 'RUNNING') return 'RUNNING'
  if (progress.openTaskCount > 0) return 'DELIVERING'
  if (progress.executionStatus === 'DONE') return 'FINISHED'
  if (progress.executionStatus === 'PENDING') return 'EXECUTION_PENDING'
  if (c.approvalStatus !== 'APPROVED' || !c.startTime || !c.endTime || progress.taskCount > 0) return 'ACTIVE'
  const start = shanghaiTimestamp(c.startTime)
  const end = shanghaiTimestamp(c.endTime)
  if (!Number.isFinite(start) || !Number.isFinite(end) || end < start) return 'ACTIVE'
  if (now > end) return 'ELAPSED'
  return now < start ? 'ACTIVATED' : 'AWAITING'
}

/** 审批状态使用独立文案，避免与执行状态的 PENDING（待处理）混淆。 */
export const approvalLabel: Record<string, string> = {
  PENDING: '待审批',
  APPROVED: '已批准',
  REJECTED: '已驳回',
}

/**
 * 将审批状态映射为标签语义色；空值返回 neutral。
 */
export const approvalTone = (status?: string | null): 'success' | 'warning' | 'danger' | 'neutral' => {
  switch (status) {
    case 'APPROVED':
      return 'success'
    case 'PENDING':
      return 'warning'
    case 'REJECTED':
      return 'danger'
    default:
      return 'neutral'
  }
}

/**
 * 统一的业务状态中文标签：审批状态优先映射，其余复用执行状态映射。
 */
type DraftState = { approvalStatus?: string | null; current?: boolean; status?: string; expiresAt?: string | null }

export const isDraftExpired = (draft: DraftState, now = Date.now()) =>
  draft.status === 'EXPIRED' || (!!draft.expiresAt && now > shanghaiTimestamp(draft.expiresAt))

export const draftStatusLabel = (draft: DraftState, now = Date.now()) => {
  if (draft.current === false) return '历史版本'
  if (draft.approvalStatus) return approvalLabel[draft.approvalStatus] ?? draft.approvalStatus
  if (draft.status === 'CONFIRMED') return '已提交审核'
  if (isDraftExpired(draft, now)) return '已过期'
  if (draft.status === 'VALIDATED') return '待提交审批'
  return statusLabel[draft.status ?? ''] ?? draft.status ?? '—'
}
