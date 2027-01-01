import type { CampaignDraft } from '@/types/investigation'
import type {
  AttributionView,
  CampaignDetail,
  CampaignListItem,
  DashboardSummary,
  DashboardTrends,
  DeliveryDetail,
  DeliveryListItem,
  EventView,
  PageResponse,
  SystemStatus,
  TrendPoint,
  UserDetail,
  UserListItem,
} from '@/types/api'

export const isDemoMode = import.meta.env.VITE_DEMO_MODE === 'true'

const now = Date.now()
/**
 * 以模块加载时的 now 为基准，将 minutesAgo 分钟偏移转换为 ISO 时间；负数表示未来时间。
 */
const at = (minutesAgo: number) => new Date(now - minutesAgo * 60_000).toISOString()

/**
 * 求值演示数据工厂或直接使用给定值，并深拷贝后包装为 Promise，避免页面修改共享样例。
 */
export const demoResolve = <T>(value: T | (() => T)): Promise<T> =>
  Promise.resolve(structuredClone(typeof value === 'function' ? (value as () => T)() : value))

const campaignRows: CampaignListItem[] = [
  { id: 2001, name: '高活跃未购买用户召回', status: 'ACTIVE', triggerType: 'SCHEDULED', channel: 'IN_APP', audience: 128430, sent: 42800, delivered: 42500, clicked: 5393, converted: 1268, deliveryRate: 0.993, clickRate: 0.1269, conversionRate: 0.2351, createdAt: at(85), createdBy: 1024 },
  { id: 2002, name: '购物车 24 小时挽回', status: 'ACTIVE', triggerType: 'DELAYED', channel: 'PUSH', audience: 89420, sent: 31890, delivered: 31600, clicked: 2841, converted: 902, deliveryRate: 0.9909, clickRate: 0.0899, conversionRate: 0.3175, createdAt: at(260), createdBy: 1024 },
  { id: 2003, name: '商品浏览实时促销', status: 'DRAFT', triggerType: 'SCHEDULED', channel: 'IN_APP', audience: 52400, sent: 22400, delivered: 22100, clicked: 2200, converted: 680, deliveryRate: 0.9866, clickRate: 0.0995, conversionRate: 0.3091, createdAt: at(520), createdBy: 1024 },
]

/**
 * 从 Campaign 列表样例组合固定规则、人群与效果详情，仅供演示展示。
 */
const campaignDescriptions: Record<string, string> = {
  SCHEDULED: '召回近期活跃且未购买的用户。',
  DELAYED: '提醒仍有商品留在购物车的用户。',
  EVENT: '根据商品浏览规则发送优惠信息。',
}
const detailFor = (campaign: CampaignListItem): CampaignDetail => ({
  campaign: {
    id: campaign.id,
    name: campaign.name,
    description: campaignDescriptions[campaign.triggerType] ?? '',
    status: campaign.status,
    triggerType: campaign.triggerType,
    channel: campaign.channel,
    userDailyLimit: 1,
    campaignWeeklyLimit: 3,
    startTime: at(20),
    nextTriggerAt: campaign.triggerType === 'SCHEDULED' ? at(-120) : undefined,
    delaySeconds: campaign.triggerType === 'DELAYED' ? 86_400 : undefined,
    createdAt: campaign.createdAt,
    updatedAt: at(12),
    createdBy: campaign.createdBy,
    sourceDraftId: campaign.id === 2003 ? 501 : null,
    businessVersion: campaign.id === 2003 ? 2 : null,
    approvalStatus: campaign.id === 2003 ? 'PENDING' : null,
    approvedVersion: null,
    reviewedBy: null,
    reviewedAt: null,
    reviewReason: null,
  },
  rules: campaign.triggerType === 'SCHEDULED' ? [
    { id: 1, name: 'activeDays7d', type: 'PROFILE', config: { metricType: 'active_days_7d', operator: 'GTE', threshold: 2 }, priority: 0, enabled: true },
    { id: 2, name: 'orderCount30d', type: 'PROFILE', config: { metricType: 'order_count_30d', operator: 'EQ', threshold: 0 }, priority: 0, enabled: true },
  ] : campaign.triggerType === 'EVENT' ? [
    { id: 3, name: '浏览商品分类', type: 'EVENT', config: { propertyKey: 'category', propertyValue: 'AI' }, priority: 0, enabled: true },
  ] : [],
  audience: { estimatedCount: campaign.audience, dataVersion: 'window-20260830-1030', previewAt: at(60), calculationMode: 'ESTIMATE', warnings: [] },
  deliverySummary: { sent: campaign.sent, delivered: campaign.delivered, clicked: campaign.clicked, converted: campaign.converted, deliveryRate: campaign.deliveryRate, clickRate: campaign.clickRate, conversionRate: campaign.conversionRate },
  attributionSummary: { convertedUsers: campaign.converted, attributionRecords: campaign.converted + 12, model: 'CLICK_LAST_TOUCH', windowHours: 24 },

})

const userRows: UserListItem[] = [
  { userId: 1024, nickname: '演示用户 A', status: 1, lastActiveAt: at(18), activeDays7d: 6, orderCount30d: 1, spend30d: 328, tags: [] },
  { userId: 1025, nickname: '演示用户 B', status: 1, lastActiveAt: at(46), activeDays7d: 7, orderCount30d: 0, spend30d: 0, tags: [] },
  { userId: 1026, nickname: '演示用户 C', status: 1, lastActiveAt: at(72), activeDays7d: 5, orderCount30d: 0, spend30d: 0, tags: [] },
  { userId: 1027, nickname: '对照用户 D', status: 1, lastActiveAt: at(190), activeDays7d: 1, orderCount30d: 0, spend30d: 0, tags: [] },
  { userId: 1028, nickname: '对照用户 E', status: 0, lastActiveAt: at(340), activeDays7d: 6, orderCount30d: 0, spend30d: 0, tags: [] },
]

const eventRows: EventView[] = [
  { id: 1, eventId: 'evt_1024_001', userId: 1024, eventType: 'CONTENT_VIEW', targetId: 8866, eventTime: at(18), receivedAt: at(17), effectiveEventTime: at(18), clockSkew: false, properties: { category: 'AI', duration: 5000 } },
  { id: 2, eventId: 'evt_1024_002', userId: 1024, eventType: 'REMOVE_CART', targetId: 8866, eventTime: at(31), receivedAt: at(31), effectiveEventTime: at(31), clockSkew: false, properties: { cartItemId: 'cart-8866' } },
  { id: 3, eventId: 'evt_1025_001', userId: 1025, eventType: 'ADD_CART', targetId: 1002, eventTime: at(46), receivedAt: at(46), effectiveEventTime: at(46), clockSkew: false, properties: { cartItemId: 'cart-1002' } },
  { id: 4, eventId: 'evt_1026_001', userId: 1026, eventType: 'CLICK', eventTime: at(72), receivedAt: at(72), effectiveEventTime: at(72), clockSkew: false, properties: {} },
  { id: 5, eventId: 'evt_1024_003', userId: 1024, eventType: 'ORDER_PAID', targetId: 9999, eventTime: at(120), receivedAt: at(119), effectiveEventTime: at(120), clockSkew: false, properties: { price: 328, orderId: 'ord_demo_01' } },
]

const deliveryRows: DeliveryListItem[] = [
  { taskId: 7001, campaignId: 2001, campaignName: '高活跃未购买用户召回', userId: 1024, channel: 'IN_APP', status: 'SENT', dispatchStatus: 'PUBLISHED', retryCount: 0, createdAt: at(40), sentAt: at(39) },
  { taskId: 7002, campaignId: 2001, campaignName: '高活跃未购买用户召回', userId: 1025, channel: 'IN_APP', status: 'SENT', dispatchStatus: 'PUBLISHED', retryCount: 0, createdAt: at(42), sentAt: at(41) },
  { taskId: 7003, campaignId: 2002, campaignName: '购物车 24 小时挽回', userId: 1026, channel: 'PUSH', status: 'WAIT_RETRY', dispatchStatus: 'PENDING', retryCount: 1, createdAt: at(62) },
  { taskId: 7004, campaignId: 2001, campaignName: '高活跃未购买用户召回', userId: 1026, channel: 'IN_APP', status: 'SENT', dispatchStatus: 'PUBLISHED', retryCount: 0, createdAt: at(75), sentAt: at(74) },
]

const attributionRows: AttributionView[] = [
  { id: 9001, userId: 1024, campaignId: 2001, campaignName: '高活跃未购买用户召回', clickEventId: 8101, targetEventId: 'evt_order_demo_01', taskId: 7001, attributionModel: 'CLICK_LAST_TOUCH', attributionWindowHours: 24, creditedAt: at(110) },
  { id: 9002, userId: 1025, campaignId: 2002, campaignName: '购物车 24 小时挽回', clickEventId: 8102, targetEventId: 'evt_order_demo_02', taskId: 7002, attributionModel: 'CLICK_LAST_TOUCH', attributionWindowHours: 24, creditedAt: at(250) },
]

/**
 * 按从一开始的页码切分内存列表，返回条目、总数和总页数；参数合法性由调用方保证。
 */
const page = <T>(items: T[], pageNumber = 1, pageSize = 10): PageResponse<T> => ({
  items: items.slice((pageNumber - 1) * pageSize, pageNumber * pageSize),
  page: pageNumber,
  pageSize,
  total: items.length,
  totalPages: Math.ceil(items.length / pageSize),
})

export const demoData = {
  /**
   * 返回固定的演示运营指标，不代表真实业务查询结果。
   */
  dashboardSummary: (): DashboardSummary => ({ todayEvents: 12842168, activeUsers: 356789, runningCampaigns: 23, todayDeliveries: 2156789, todayAttempts: 2187413, deliverySuccessRate: 0.986, todayClicks: 215678, todayConversions: 32456, todayAttributions: 32456 }),
  /**
   * 生成二十四点事件曲线与固定七点触达、转化演示序列。
   */
  dashboardTrends: (): DashboardTrends => ({
    events: Array.from({ length: 24 }, (_, index) => ({ label: `${String(index).padStart(2, '0')}:00`, value: Math.round(180000 + Math.sin(index / 3) * 120000 + index * 27000) })),
    deliveries: [1.64, 1.97, 1.58, 2.12, 2.22, 2.34, 2.12].map((value, index) => ({ label: `08-${String(index + 1).padStart(2, '0')}`, value: Math.round(value * 1_000_000) })),
    conversions: [0.032, 0.038, 0.031, 0.041, 0.044, 0.048, 0.043].map((value, index) => ({ label: `08-${String(index + 1).padStart(2, '0')}`, value })),
  }),
  /**
   * 按名称包含和状态筛选演示 Campaign，再按指定页码和每页条数分页。
   */
  campaigns: (pageNumber: number, pageSize: number, keyword?: string, status?: string) => {
    const filtered = campaignRows.filter((row) => (!keyword || row.name.includes(keyword)) && (!status || row.status === status))
    return page(filtered, pageNumber, pageSize)
  },
  /**
   * 查找演示 Campaign 并组合详情；ID 未匹配时回退为第一条样例。
   */
  campaignDetail: (campaignId: number) => detailFor(campaignRows.find((row) => row.id === campaignId) ?? campaignRows[0]),
  /**
   * 根据演示 Campaign 详情组成绩效视图；ID 未匹配时以首条样例数据构造。
   */
  performance: (campaignId: number) => {
    const detail = detailFor(campaignRows.find((row) => row.id === campaignId) ?? campaignRows[0])
    return { campaignId, targetAudienceCount: detail.deliverySummary.sent, sentCount: detail.deliverySummary.sent, deliveredCount: detail.deliverySummary.delivered, clickedCount: detail.deliverySummary.clicked, convertedCount: detail.deliverySummary.converted, unsubscribeCount: 0, attributedRecordCount: detail.attributionSummary.attributionRecords, estimatedAudienceCount: detail.audience.estimatedCount, previewAt: detail.audience.previewAt, approvalStatus: 'APPROVED' as const, deliveryRate: detail.deliverySummary.deliveryRate, clickRate: detail.deliverySummary.clickRate, conversionRate: detail.deliverySummary.conversionRate, unsubscribeRate: 0, calculatedAt: at(8) }
  },
  /**
   * 以演示 Campaign 的发送量乘以固定比例生成七点趋势；未知 ID 的发送基数为零。
   */
  campaignTrend: (campaignId: number): TrendPoint[] => {
    const sent = campaignRows.find((row) => row.id === campaignId)?.sent ?? 0
    return [0.48, 0.64, 0.58, 0.77, 0.83, 0.91, 1].map((scale, index) => ({ label: `08-${String(index + 1).padStart(2, '0')}`, value: Math.round(sent * scale) }))
  },
  /**
   * 按用户 ID 或昵称关键词筛选演示画像，再进行内存分页。
   */
  users: (pageNumber: number, pageSize: number, keyword?: string) => page(userRows.filter((row) => !keyword || String(row.userId).includes(keyword) || row.nickname?.includes(keyword)), pageNumber, pageSize),
  /**
   * 组合演示用户画像、固定指标、标签和事件；未知用户 ID 回退到第一条样例。
   */
  userDetail: (userId: number): UserDetail => {
    const user = userRows.find((row) => row.userId === userId) ?? userRows[0]
    return { profile: { userId: user.userId, nickname: user.nickname, status: user.status, createdAt: at(60 * 24 * 90), updatedAt: at(18) }, lastActiveAt: user.lastActiveAt, todayViews: 42, windowMetrics: { activeDays7d: user.activeDays7d, spend30d: user.spend30d, orderCount30d: user.orderCount30d }, tags: user.tags, recentEvents: page(eventRows.filter((event) => event.userId === user.userId), 1, 20) }
  },
  /**
   * 按可选事件类型和用户 ID 筛选演示事件，并返回分页结果。
   */
  events: (pageNumber: number, pageSize: number, eventType?: string, userId?: number) => page(eventRows.filter((row) => (!eventType || row.eventType === eventType) && (!userId || row.userId === userId)), pageNumber, pageSize),
  /**
   * 按业务事件 ID 查找演示事件，未命中时回退到第一条样例。
   */
  event: (eventId: string) => eventRows.find((row) => row.eventId === eventId) ?? eventRows[0],
  /**
   * 按 Campaign、用户 ID 包含关系和状态筛选演示触达任务，再返回分页结果。
   */
  deliveries: (pageNumber: number, pageSize: number, campaignId?: number, userId?: string, status?: string) => page(deliveryRows.filter((row) => (!campaignId || row.campaignId === campaignId) && (!userId || String(row.userId).includes(userId)) && (!status || row.status === status)), pageNumber, pageSize),
  /**
   * 组合演示任务、可选发送记录、点击与关联归因；未知 taskId 回退为第一条任务。
   */
  delivery: (taskId: number): DeliveryDetail => { const task = deliveryRows.find((row) => row.taskId === taskId) ?? deliveryRows[0]; return { task, record: task.sentAt ? { id: null, taskId: task.taskId, campaignId: task.campaignId, userId: task.userId, channel: task.channel, status: 'SENT', sentAt: task.sentAt } : null, clicks: task.taskId === 7001 ? [{ id: 8101, taskId, userId: task.userId, clickSource: 'IN_APP', clickTime: at(30), properties: {} }] : [], attributions: attributionRows.filter((row) => row.taskId === task.taskId) } },
  /**
   * 按 Campaign 和用户 ID 包含关系筛选演示归因记录，再执行内存分页。
   */
  attributions: (pageNumber: number, pageSize: number, campaignId?: number, userId?: string) => page(attributionRows.filter((row) => (!campaignId || row.campaignId === campaignId) && (!userId || String(row.userId).includes(userId))), pageNumber, pageSize),
  /**
   * 按主键查找演示归因，未命中时回退为第一条样例。
   */
  attribution: (id: number) => attributionRows.find((row) => row.id === id) ?? attributionRows[0],
  /**
   * 返回演示用草稿列表（含一个待审批方案），不代表真实持久化结果。
   */
  drafts: (): CampaignDraft[] => [
    {
      draftId: 501, rootId: 501, revision: 2, status: 'CONFIRMED',
      dsl: {
        campaignName: '澄露护肤定时召回', objective: 'RETENTION', channel: 'IN_APP',
        audience: { logic: 'AND', conditions: [
          { field: 'activeDays7d', operator: 'GTE', value: 2 },
          { field: 'orderCount30d', operator: 'EQ', value: 0 },
        ] },
        messageContent: '澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。',
        schedule: { type: 'ONCE', sendAt: '2026-12-30T10:00:00+08:00', timezone: 'Asia/Shanghai' },
        frequencyCap: { maxTimes: 1, windowHours: 24 }, promotionFacts: [],
      },
      errors: [], warnings: [], estimatedAudienceCount: 100, dataVersion: 'window-20261229-0800',
      previewAt: at(20), approvalStatus: 'PENDING', campaignId: 2003, campaignStatus: 'DRAFT',
      reviewReason: null, current: true, own: true, expiresAt: at(-1200),
    },
    {
      draftId: 502, rootId: 502, revision: 1, status: 'VALIDATED',
      dsl: {
        campaignName: '近期活跃未支付用户召回（草稿）', objective: 'RETENTION', channel: 'IN_APP',
        audience: { logic: 'AND', conditions: [
          { field: 'activeDays7d', operator: 'GTE', value: 2 },
          { field: 'orderCount30d', operator: 'EQ', value: 0 },
        ] },
        messageContent: '欢迎回到澄露护肤，探索适合你的日常护理方案。',
        schedule: { type: 'ONCE', sendAt: '2026-12-31T10:00:00+08:00', timezone: 'Asia/Shanghai' },
        frequencyCap: { maxTimes: 1, windowHours: 24 }, promotionFacts: [],
      },
      errors: [], warnings: [], estimatedAudienceCount: 100, dataVersion: 'window-20261229-0800',
      previewAt: at(10), approvalStatus: null, campaignId: null, campaignStatus: null,
      reviewReason: null, current: true, own: true, expiresAt: at(-1200),
    },
  ],
  /**
   * 返回演示用固定 UP 状态，不执行真实服务健康检查。
   */
  system: (): SystemStatus => ({ backend: 'UP', mysql: 'UP', redis: 'UP', kafka: 'UP' }),
}
