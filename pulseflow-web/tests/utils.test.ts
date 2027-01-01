import { describe, expect, it } from 'vitest'

import { formatCurrency, formatNumber, formatPercent, frequencyLabel, shanghaiTimestamp } from '@/utils/format'
import { campaignState, draftStatusLabel, getStatusLabel, statusTone } from '@/utils/status'

describe('format helpers', () => {
  it('formats KPI numbers and rates for the console', () => {
    expect(formatNumber(128430)).toBe('128,430')
    expect(formatCurrency(880.5)).toContain('880.50')
    expect(formatPercent(0.126)).toBe('12.6%')
  })
})

describe('status mapping', () => {
  const scheduled = {
    status: 'ACTIVE', triggerType: 'SCHEDULED', approvalStatus: 'APPROVED' as const,
    startTime: '2027-01-01T10:00:00', endTime: '2027-01-01T11:00:00',
    progress: { executionStatus: null, taskCount: 0, openTaskCount: 0 },
  }
  it('distinguishes activation, elapsed time and missing evidence without inferring execution', () => {
    const start = Date.parse('2027-01-01T02:00:00Z')
    expect(shanghaiTimestamp(scheduled.startTime)).toBe(start)
    expect(campaignState(scheduled, start - 1)).toBe('ACTIVATED')
    expect(campaignState(scheduled, start)).toBe('AWAITING')
    expect(campaignState(scheduled, start + 3600000)).toBe('AWAITING')
    expect(campaignState(scheduled, start + 3600001)).toBe('ELAPSED')
    expect(campaignState({ ...scheduled, endTime: null }, start + 3600001)).toBe('ACTIVE')
    expect(campaignState({ ...scheduled, progress: null })).toBe('ACTIVE')
    expect(campaignState({ ...scheduled, status: 'CANCELLED' })).toBe('CANCELLED')
    expect(campaignState({ ...scheduled, status: 'CLOSED' })).toBe('CLOSED')
    expect(campaignState({ ...scheduled, status: 'DRAFT', approvalStatus: 'REJECTED' })).toBe('REJECTED')
    expect(draftStatusLabel({ approvalStatus: 'APPROVED', current: false })).toBe('历史版本')
  })

  it('separates selection completion from actual delivery work', () => {
    const progress = { executionStatus: 'DONE', taskCount: 4, openTaskCount: 1 }
    expect(campaignState({ ...scheduled, progress })).toBe('DELIVERING')
    expect(campaignState({ ...scheduled, progress: { ...progress, openTaskCount: 0 } })).toBe('FINISHED')
    expect(campaignState({ ...scheduled, progress: { ...progress, executionStatus: 'FAILED' } })).toBe('EXECUTION_FAILED')
    expect(campaignState({
      ...scheduled, progress: { executionStatus: 'PENDING', taskCount: 0, openTaskCount: 0 },
    }, Date.parse('2027-01-01T03:16:00Z'))).toBe('EXECUTION_PENDING')
  })

  it('uses natural-day and per-campaign quotas rather than a sliding hours label', () => {
    expect(frequencyLabel({ windowHours: 24, maxTimes: 1 })).toContain('同一账号在上海自然日内跨活动最多一次')
    expect(frequencyLabel({ windowHours: 24, maxTimes: 2 })).toContain('上海自然日内跨活动最多 2 次。本活动每账号最多 1 次')
    expect(frequencyLabel({ windowHours: 168, maxTimes: 2 })).toContain('上海自然日内跨活动最多 3 次。本活动每账号最多 2 次')
  })
  it('labels active campaigns and failed deliveries', () => {
    expect(getStatusLabel('ACTIVE')).toBe('已激活')
    expect(statusTone('FAILED')).toBe('danger')
  })
})
