export interface ApiEnvelope<T> {
  code: number
  message: string
  data: T
}

export interface PageResponse<T> {
  items: T[]
  page: number
  pageSize: number
  total: number
  totalPages: number
}

export interface DashboardSummary {
  todayEvents: number
  activeUsers: number
  runningCampaigns: number
  todayDeliveries: number
  todayAttempts: number
  deliverySuccessRate: number
  todayClicks: number
  todayConversions: number
  todayAttributions: number
}

export interface TrendPoint {
  label: string
  value: number
}

export interface DashboardTrends {
  events: TrendPoint[]
  deliveries: TrendPoint[]
  conversions: TrendPoint[]
}

export interface CampaignState {
  status: string
  triggerType: string
  startTime?: string | null
  endTime?: string | null
  approvalStatus?: 'PENDING' | 'APPROVED' | 'REJECTED' | null
  progress?: { executionStatus: string | null; taskCount: number; openTaskCount: number } | null
}

export interface CampaignListItem extends CampaignState {
  id: number
  name: string
  channel: string
  audience: number
  /** 有首次发送尝试时间的任务数（含失败） */
  sent: number
  /** 成功发送任务数 status=SENT 且 sentAt 非空 */
  delivered: number
  clicked: number
  converted: number
  deliveryRate: number
  clickRate: number
  conversionRate: number
  createdAt?: string
  createdBy?: number
}

export interface CampaignView extends CampaignState {
  messageTemplate?: string | null
  id: number
  name: string
  description?: string
  channel: string
  eventTypes?: string
  cronExpression?: string
  delaySeconds?: number
  userDailyLimit?: number
  campaignWeeklyLimit?: number
  nextTriggerAt?: string
  lastTriggerAt?: string
  createdAt?: string
  updatedAt?: string
  createdBy?: number
  sourceDraftId?: number | null
  businessVersion?: number | null
  approvedVersion?: number | null
  reviewedBy?: number | null
  reviewedAt?: string | null
  reviewReason?: string | null
}

export interface RuleView {
  id: number
  name: string
  type: string
  config: Record<string, unknown> | unknown
  priority?: number
  enabled: boolean
}

export interface AudienceView {
  estimatedCount: number | null
  dataVersion?: string | null
  previewAt?: string | null
  calculationMode?: string
  warnings: string[]
}

export interface DeliverySummary {
  sent: number
  delivered: number
  clicked: number
  converted: number
  deliveryRate: number
  clickRate: number
  conversionRate: number
}

export interface AttributionSummary {
  /** 有效归因去重转化人数 */
  convertedUsers: number
  /** 有效归因记录数 */
  attributionRecords: number
  model?: string
  windowHours?: number
}

export interface CampaignDetail {
  campaign: CampaignView
  rules: RuleView[]
  audience: AudienceView
  deliverySummary: DeliverySummary
  attributionSummary: AttributionSummary
}

export interface PerformanceView {
  campaignId: number
  targetAudienceCount: number
  sentCount: number
  deliveredCount: number
  clickedCount: number
  convertedCount: number
  unsubscribeCount: number
  attributedRecordCount: number
  estimatedAudienceCount?: number | null
  previewAt?: string | null
  approvalStatus?: 'PENDING' | 'APPROVED' | 'REJECTED' | null
  deliveryRate: number
  clickRate: number
  conversionRate: number
  unsubscribeRate: number
  calculatedAt?: string
}

export interface UserListItem {
  userId: number
  nickname?: string
  avatar?: string
  status: number
  lastActiveAt?: string
  activeDays7d: number | null
  orderCount30d: number | null
  spend30d: number | null
  tags: string[]
}

export interface UserProfileView {
  userId: number
  nickname?: string
  avatar?: string
  status: number
  createdAt?: string
  updatedAt?: string
}

export interface EventView {
  id: number
  eventId: string
  userId: number
  eventType: string
  targetId?: number
  eventTime?: string
  receivedAt?: string
  effectiveEventTime?: string
  clockSkew: boolean
  properties: Record<string, any>
}

export interface UserDetail {
  profile: UserProfileView
  lastActiveAt?: string | null
  todayViews: number
  windowMetrics: Partial<Pick<UserListItem, 'activeDays7d' | 'orderCount30d' | 'spend30d'>>
  tags: string[]
  recentEvents: PageResponse<EventView>
}

export interface DeliveryListItem {
  taskId: number
  campaignId: number
  campaignName?: string
  userId: number
  channel: string
  status: string
  dispatchStatus?: string
  retryCount: number
  triggerEventId?: string
  createdAt?: string
  sentAt?: string
}

export interface DeliveryRecordView {
  /** Removed database identity; result is projected from taskId. */
  id: null
  taskId: number
  campaignId: number
  userId: number
  channel: string
  status: string
  sentAt?: string
  errorMessage?: string
}

export interface ClickView {
  id: number
  taskId?: number
  userId: number
  clickSource?: string
  clickTime?: string
  properties: Record<string, any>
}

export interface AttributionView {
  id: number
  userId: number
  campaignId?: number
  campaignName?: string
  clickEventId?: number
  targetEventId: string
  taskId?: number
  attributionModel: string
  attributionWindowHours: number
  creditedAt?: string
}

export interface DeliveryDetail {
  task: DeliveryListItem
  record?: DeliveryRecordView | null
  clicks: ClickView[]
  attributions: AttributionView[]
}

export interface SystemStatus {
  backend: string
  mysql: string
  redis: string
  kafka: string
}

export interface AuthSession {
  operatorId: number
  role: string
  displayName: string
  tokenName?: string
  tokenValue?: string | null
  loginId?: string
}
