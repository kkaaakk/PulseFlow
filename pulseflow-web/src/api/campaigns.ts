import { apiRequest } from './http'
import { demoData } from './demo'
import type { CampaignDraft, CampaignDsl } from '@/types/investigation'
import type {
  CampaignDetail,
  CampaignListItem,
  PageResponse,
  PerformanceView,
  DeliveryListItem,
 AttributionView,
  TrendPoint,
} from '@/types/api'

export interface CampaignListQuery {
  page?: number
  pageSize?: number
  keyword?: string
  status?: string
  createdBy?: number
}

/**
 * 按 query 中的分页、关键词、状态和创建者查询 Campaign；演示模式支持其本地已实现的筛选条件。
 */
export const listCampaigns = (query: CampaignListQuery = {}) => apiRequest<PageResponse<CampaignListItem>>({ method: 'GET', url: '/campaigns', params: query }, () => demoData.campaigns(query.page ?? 1, query.pageSize ?? 10, query.keyword, query.status))

/**
 * 按 campaignId 获取规则、人群、触达与归因组合详情。
 */
export const getCampaign = (campaignId: number) => apiRequest<CampaignDetail>({ method: 'GET', url: `/campaigns/${campaignId}` }, () => demoData.campaignDetail(campaignId))

/**
 * 读取指定 Campaign 的绩效视图，不在浏览器重算后端统计口径。
 */
export const getCampaignPerformance = (campaignId: number) => apiRequest<PerformanceView>({ method: 'GET', url: `/campaigns/${campaignId}/performance` }, () => demoData.performance(campaignId))

/**
 * 查询指定 Campaign 最近 days 天的触达日趋势，默认七天；演示模式使用固定七点序列。
 */
export const getCampaignDeliveryTrend = (campaignId: number, days = 7) => apiRequest<TrendPoint[]>({ method: 'GET', url: `/campaigns/${campaignId}/performance/trend`, params: { days } }, () => demoData.campaignTrend(campaignId))


/**
 * 分页读取指定 Campaign 的触达任务，默认每页十条。
 */
export const getCampaignDeliveries = (campaignId: number, page = 1, pageSize = 10) => apiRequest<PageResponse<DeliveryListItem>>({ method: 'GET', url: `/campaigns/${campaignId}/deliveries`, params: { page, pageSize } }, () => demoData.deliveries(page, pageSize, campaignId))

/**
 * 分页读取指定 Campaign 的归因记录，默认每页十条。
 */
export const getCampaignAttributions = (campaignId: number, page = 1, pageSize = 10) => apiRequest<PageResponse<AttributionView>>({ method: 'GET', url: `/campaigns/${campaignId}/attribution`, params: { page, pageSize } }, () => demoData.attributions(page, pageSize, campaignId))

export interface DraftDecisionResult {
  campaignId: number
  approvalStatus: 'APPROVED' | 'REJECTED'
  businessVersion: number
  idempotent: boolean
}

export interface SubmitDraftResult {
  campaignId: number
  draftId: number
  idempotent: boolean
}

/**
 * 查询当前登录人可见的草稿：运营为本人草稿，审批人为已提交审批的方案。
 */
export const listCampaignDrafts = () => apiRequest<CampaignDraft[]>({ method: 'GET', url: '/campaign-drafts' }, () => demoData.drafts())

/**
 * 读取单个草稿并校验列表项中的版本与审批信息。
 */
export const getCampaignDraft = (draftId: number) => apiRequest<CampaignDraft>({ method: 'GET', url: `/campaign-drafts/${draftId}` }, () => demoData.drafts().find(item => item.draftId === draftId) ?? demoData.drafts()[0])

/**
 * 修改草稿业务配置：服务端生成新版本并使旧审批授权失效。requestId 用于超时重试幂等。
 */
export const updateCampaignDraft = (draftId: number, requestId: string, dsl: CampaignDsl) => apiRequest<CampaignDraft>({ method: 'PUT', url: `/campaign-drafts/${draftId}`, data: { requestId, dsl } }, () => ({ ...demoData.drafts()[0], draftId: draftId + 1, revision: (demoData.drafts()[0].revision ?? 1) + 1, dsl, approvalStatus: null, campaignId: null, campaignStatus: null, status: 'VALIDATED' }))

/**
 * 重新计算最新未提交草稿的人群预估，返回新的预估人数与时间。
 */
export const refreshCampaignDraftPreview = (draftId: number) => apiRequest<CampaignDraft>({ method: 'POST', url: `/campaign-drafts/${draftId}/refresh-preview` }, () => ({ ...demoData.drafts()[0], draftId, previewAt: new Date().toISOString() }))

/**
 * 提交当前草稿版本供人工审批，生成待审批的 DRAFT 活动；重复提交返回同一活动。
 */
export const submitCampaignDraft = (draftId: number) => apiRequest<SubmitDraftResult>({ method: 'POST', url: `/campaign-drafts/${draftId}/confirm` }, () => ({ campaignId: 2003, draftId, idempotent: false }))

/**
 * 有审批权限的用户对待审活动当前业务版本做批准或驳回决定。
 */
export const decideCampaign = (campaignId: number, revision: number, approve: boolean, reason?: string) => apiRequest<DraftDecisionResult>({ method: 'POST', url: `/campaigns/${campaignId}/decision`, data: { revision, approve, reason } }, () => ({ campaignId, approvalStatus: approve ? 'APPROVED' : 'REJECTED', businessVersion: revision, idempotent: false }))
