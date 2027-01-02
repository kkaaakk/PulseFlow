import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox, type MessageBoxData } from 'element-plus'

import Campaigns from '@/views/Campaigns.vue'
import CampaignDetail from '@/views/CampaignDetail.vue'
import * as api from '@/api/campaigns'
import { useAuthStore } from '@/stores/auth'
import type { CampaignDetail as CampaignDetailData, CampaignListItem, PageResponse } from '@/types/api'
import type { CampaignDraft } from '@/types/investigation'

const { pushMock } = vi.hoisted(() => ({ pushMock: vi.fn() }))

vi.mock('@/api/campaigns', () => ({
  listCampaigns: vi.fn(), listCampaignDrafts: vi.fn(), getCampaignDraft: vi.fn(),
  updateCampaignDraft: vi.fn(), refreshCampaignDraftPreview: vi.fn(),
  submitCampaignDraft: vi.fn(), decideCampaign: vi.fn(),
  getCampaign: vi.fn(), getCampaignDeliveryTrend: vi.fn(),
}))
vi.mock('vue-router', () => ({
  useRouter: () => ({ push: pushMock }),
  useRoute: () => ({ params: { id: '2001' } }),
}))

const baseDsl = {
  schemaVersion: 1,
  campaignName: '澄露护肤定时召回', objective: 'RETENTION', channel: 'IN_APP',
  audience: { logic: 'AND' as const, conditions: [
    { field: 'activeDays7d', operator: 'GTE', value: 2, valueType: 'INTEGER' },
    { field: 'activeDays7d', operator: 'LTE', value: 5, valueType: 'INTEGER' },
    { field: 'orderCount30d', operator: 'EQ', value: 0, valueType: 'INTEGER' },
  ] },
  messageContent: '澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。',
  schedule: { type: 'ONCE', sendAt: '2026-12-30T10:00:00+08:00', timezone: 'Asia/Shanghai' },
  frequencyCap: { maxTimes: 1, windowHours: 24 }, promotionFacts: [],
}

const pendingDraft: CampaignDraft = {
  draftId: 11, rootId: 11, revision: 2, status: 'CONFIRMED', dsl: baseDsl,
  errors: [], warnings: [], estimatedAudienceCount: 100, dataVersion: 'window-20261229-0800',
  previewAt: '2026-12-29T08:00:00+08:00', approvalStatus: 'PENDING', campaignId: 99,
  campaignStatus: 'DRAFT', reviewReason: null, current: true, own: true,
}

const editableDraft: CampaignDraft = {
  ...pendingDraft, draftId: 12, rootId: 12, revision: 1, status: 'VALIDATED',
  approvalStatus: null, campaignId: null, campaignStatus: null,
}

const campaignRows: PageResponse<CampaignListItem> = {
  items: [{
    id: 2001, name: '澄露护肤定时召回', status: 'ACTIVE', triggerType: 'SCHEDULED', channel: 'IN_APP',
    audience: 100, sent: 200, delivered: 200, clicked: 10, converted: 6,
    deliveryRate: 1, clickRate: 0.2, conversionRate: 0.3, createdAt: '2026-12-28T10:00:00',
  }],
  page: 1, pageSize: 10, total: 1, totalPages: 1,
}

const detail: CampaignDetailData = {
  campaign: {
    id: 2001, name: '澄露护肤定时召回', status: 'DRAFT', triggerType: 'SCHEDULED', channel: 'IN_APP',
    startTime: '2026-12-30T10:00:00', endTime: '2026-12-30T11:00:00',
    sourceDraftId: 11, businessVersion: 2, approvalStatus: 'PENDING', approvedVersion: null,
    createdBy: 1024, createdAt: '2026-12-28T10:00:00',
  },
  rules: [{
    id: 1, name: 'activeDays7d', type: 'PROFILE',
    config: { threshold: 2, operator: 'GTE' }, priority: 0, enabled: true,
  }],
  audience: {
    estimatedCount: 100, dataVersion: 'window-20261229-0800',
    previewAt: '2026-12-29T08:00:00+08:00', calculationMode: 'ESTIMATE', warnings: [],
  },
  deliverySummary: {
    sent: 70, delivered: 60, clicked: 12, converted: 3,
    deliveryRate: 0.8571, clickRate: 0.2, conversionRate: 0.25,
  },
  attributionSummary: {
    convertedUsers: 3, attributionRecords: 4, model: 'CLICK_LAST_TOUCH', windowHours: 24,
  },
}

const wrappers: ReturnType<typeof mount>[] = []

/** 以给定角色挂载页面并登记卸载，隔离每个测试的会话状态。 */
const mountWithRole = (component: typeof Campaigns | typeof CampaignDetail, role: 'OPERATOR' | 'ADMIN') => {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.session = { operatorId: role === 'ADMIN' ? 1 : 1024, role, displayName: role }
  const wrapper = mount(component, {
    global: { plugins: [ElementPlus], stubs: { teleport: true, TrendChart: true, ElSelect: { template: '<select><slot /></select>' }, ElOption: { template: '<option><slot /></option>' }, RouterLink: { template: '<a><slot /></a>' } } },
  })
  wrappers.push(wrapper)
  return wrapper
}

const findButton = (wrapper: ReturnType<typeof mount>, label: string) =>
  wrapper.findAll('button').find(button => button.text() === label)

beforeEach(() => {
  vi.clearAllMocks()
  vi.mocked(api.listCampaigns).mockResolvedValue(structuredClone(campaignRows))
  vi.mocked(api.listCampaignDrafts).mockResolvedValue([structuredClone(pendingDraft)])
  vi.mocked(api.submitCampaignDraft).mockResolvedValue({ campaignId: 99, draftId: 12, idempotent: false })
  vi.mocked(api.decideCampaign).mockResolvedValue({ campaignId: 99, approvalStatus: 'APPROVED', businessVersion: 2, idempotent: false })
  vi.mocked(api.refreshCampaignDraftPreview).mockResolvedValue({ ...structuredClone(editableDraft), estimatedAudienceCount: 88 })
  vi.mocked(api.updateCampaignDraft).mockResolvedValue({ ...structuredClone(editableDraft), draftId: 13, rootId: 12, revision: 2, campaignName: '' } as CampaignDraft)
  vi.mocked(api.getCampaign).mockResolvedValue(structuredClone(detail))
  vi.mocked(api.getCampaignDeliveryTrend).mockResolvedValue([])
})
afterEach(() => {
  wrappers.splice(0).forEach(wrapper => wrapper.unmount())
  vi.restoreAllMocks()
})

describe('Campaigns workbench', () => {
  it('uses server clickRate instead of dividing clicked by attempts and shows success/delivered separately', async () => {
    const wrapper = mountWithRole(Campaigns, 'OPERATOR')
    await flushPromises()
    const text = wrapper.text()
    expect(wrapper.get('[aria-label="活动工作台"]').text()).toContain('活动列表')
    expect(text).toContain('发送尝试')
    expect(text).toContain('成功发送')
    expect(text).toContain('20.00%')
    expect(text).toContain('30.00%')
    // clicked/sent would be 5.00%; the list must not compute it locally.
    expect(text).not.toContain('5.00%')
  })

  it('operator sees own drafts and can submit approval but never sees approval buttons', async () => {
    const wrapper = mountWithRole(Campaigns, 'OPERATOR')
    await flushPromises()
    await wrapper.findAll('input[type="radio"]')[1].setValue(true)
    await flushPromises()
    expect(api.listCampaignDrafts).toHaveBeenCalled()
    expect(wrapper.text()).toContain('v2')
    expect(wrapper.text()).toContain('待审批')
    expect(findButton(wrapper, '批准')).toBeUndefined()
    expect(findButton(wrapper, '驳回')).toBeUndefined()
  })

  it('lets an operator review and edit a no-offer draft whose legacy response omits promotion facts', async () => {
    const dsl = { ...editableDraft.dsl }
    delete dsl.promotionFacts
    vi.mocked(api.listCampaignDrafts).mockResolvedValue([{ ...editableDraft, dsl }])
    const wrapper = mountWithRole(Campaigns, 'OPERATOR')
    await flushPromises()
    await wrapper.findAll('input[type="radio"]')[1].setValue(true)
    await flushPromises()
    await wrapper.get('.draft-name').trigger('click')
    await flushPromises()
    expect(wrapper.get('.draft-review').text()).toContain('无优惠承诺')
    expect(wrapper.get('.draft-review').text()).toContain(dsl.messageContent)
    await findButton(wrapper, '修改方案')!.trigger('click')
    await flushPromises()
    expect(wrapper.find('#draft-message').exists()).toBe(true)
  })

  it('hides expired draft actions but keeps the approval status of submitted versions', async () => {
    const expiresAt = '2020-01-01T12:00:00'
    vi.mocked(api.listCampaignDrafts).mockResolvedValue([
      { ...structuredClone(editableDraft), expiresAt },
      { ...structuredClone(pendingDraft), expiresAt },
    ])
    const wrapper = mountWithRole(Campaigns, 'OPERATOR')
    await flushPromises()
    await wrapper.findAll('input[type="radio"]')[1].setValue(true)
    await flushPromises()
    expect(wrapper.text()).toContain('已过期')
    expect(wrapper.text()).toContain('待审批')
    for (const action of ['修改方案', '重新预估', '提交审批', '修改并生成新版本']) {
      expect(findButton(wrapper, action)).toBeUndefined()
    }
    wrapper.unmount()
  })

  it('operator edits an editable draft into a new version with an idempotent request id', async () => {
    vi.mocked(api.listCampaignDrafts).mockResolvedValue([structuredClone(editableDraft)])
    const wrapper = mountWithRole(Campaigns, 'OPERATOR')
    await flushPromises()
    await wrapper.findAll('input[type="radio"]')[1].setValue(true)
    await flushPromises()
    expect(wrapper.text()).toContain('待提交审批')
    await findButton(wrapper, '修改方案')!.trigger('click')
    await flushPromises()
    await wrapper.get('#draft-name').setValue('澄露护肤定时召回第二版')
    await wrapper.get('#draft-send-at').setValue('2027-01-02T10:00')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(api.updateCampaignDraft).toHaveBeenCalledTimes(1)
    const [id, requestId, dsl] = vi.mocked(api.updateCampaignDraft).mock.calls[0]
    expect(id).toBe(12)
    expect(requestId).toMatch(/^[0-9a-f-]{36}$/)
    expect(dsl.campaignName).toBe('澄露护肤定时召回第二版')
    expect(dsl.schemaVersion).toBe(1)
    expect(dsl.channel).toBe('IN_APP')
    expect(dsl.messageContent).toBe(baseDsl.messageContent)
    expect(dsl.schedule.sendAt).toBe('2027-01-02T10:00:00+08:00')
    expect(dsl.audience.conditions).toEqual(baseDsl.audience.conditions)
    expect(dsl.promotionFacts).toEqual([])
  })

  it('admin approves a pending revision and guards against repeated clicks', async () => {
    const wrapper = mountWithRole(Campaigns, 'ADMIN')
    await flushPromises()
    await wrapper.findAll('input[type="radio"]')[1].setValue(true)
    await flushPromises()
    expect(findButton(wrapper, '批准')).toBeDefined()
    expect(findButton(wrapper, '驳回')).toBeDefined()
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as MessageBoxData)
    vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: vi.fn() }) as never)
    let resolveDecision: (value: api.DraftDecisionResult) => void = () => undefined
    vi.mocked(api.decideCampaign).mockReturnValue(new Promise(resolve => { resolveDecision = resolve }))
    await findButton(wrapper, '批准')!.trigger('click')
    await flushPromises()
    expect(findButton(wrapper, '批准')!.attributes('disabled')).toBeDefined()
    await findButton(wrapper, '批准')!.trigger('click')
    expect(api.decideCampaign).toHaveBeenCalledTimes(1)
    expect(api.decideCampaign).toHaveBeenCalledWith(99, 2, true, '核对通过')
    resolveDecision({ campaignId: 99, approvalStatus: 'APPROVED', businessVersion: 2, idempotent: false })
    await flushPromises()
    expect(api.listCampaignDrafts).toHaveBeenCalledTimes(2)
  })

  it('admin rejection requires a reason and reports version conflicts with a refresh', async () => {
    const wrapper = mountWithRole(Campaigns, 'ADMIN')
    await flushPromises()
    await wrapper.findAll('input[type="radio"]')[1].setValue(true)
    await flushPromises()
    vi.spyOn(ElMessageBox, 'prompt').mockResolvedValue({ value: ' 人群过窄 ', action: 'confirm' } as never)
    vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: vi.fn() }) as never)
    vi.mocked(api.decideCampaign).mockResolvedValueOnce({ campaignId: 99, approvalStatus: 'REJECTED', businessVersion: 2, idempotent: false })
    await findButton(wrapper, '驳回')!.trigger('click')
    await flushPromises()
    expect(api.decideCampaign).toHaveBeenCalledWith(99, 2, false, '人群过窄')

    const errorSpy = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: vi.fn() }) as never)
    vi.mocked(api.decideCampaign).mockRejectedValueOnce({ response: { status: 409 } })
    await findButton(wrapper, '驳回')!.trigger('click')
    await flushPromises()
    expect(errorSpy).toHaveBeenCalledWith(expect.stringContaining('版本或状态已变化'))
    expect(vi.mocked(api.listCampaignDrafts).mock.calls.length).toBeGreaterThanOrEqual(3)
  })
})

describe('Campaign detail', () => {
  it('shows unified metrics, approval info and hides approve actions from operators', async () => {
    const wrapper = mountWithRole(CampaignDetail, 'OPERATOR')
    await flushPromises()
    const text = wrapper.text()
    expect(text).toContain('发送尝试')
    expect(text).toContain('成功发送')
    expect(text).toContain('发送成功率')
    expect(text).toContain('85.71%')
    expect(text).toContain('20.00%')
    expect(text).toContain('25.00%')
    expect(text).toContain('待审批')
    expect(text).toContain('归因转化人数')
    expect(text).toContain('归因记录数')
    expect(text).toContain('预估数据版本')
    expect(text).toContain('尚未批准')
    expect(findButton(wrapper, '批准并激活')).toBeUndefined()
    expect(findButton(wrapper, '驳回')).toBeUndefined()
  })

  it('lets an admin approve the exact current revision from detail', async () => {
    const wrapper = mountWithRole(CampaignDetail, 'ADMIN')
    await flushPromises()
    const confirmSpy = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as MessageBoxData)
    vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: vi.fn() }) as never)
    await findButton(wrapper, '批准并激活')!.trigger('click')
    await flushPromises()
    expect(confirmSpy).toHaveBeenCalled()
    expect(api.decideCampaign).toHaveBeenCalledWith(2001, 2, true, '核对通过')
    expect(api.getCampaign).toHaveBeenCalledTimes(2)
  })
})
