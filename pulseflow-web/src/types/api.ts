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

export interface CampaignListItem {
  id: number
  name: string
  status: string
  triggerType: string
  channel: string
  audience: number
  sent: number
  clicked: number
  converted: number
  createdAt?: string
  createdBy?: number
}

export interface CampaignView {
  id: number
  name: string
  description?: string
  status: string
  triggerType: string
  channel: string
  eventTypes?: string
  cronExpression?: string
  delaySeconds?: number
  userDailyLimit?: number
  campaignWeeklyLimit?: number
  startTime?: string
  endTime?: string
  nextTriggerAt?: string
  lastTriggerAt?: string
  createdAt?: string
  updatedAt?: string
  createdBy?: number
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
  estimatedCount: number
  dataVersion?: string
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
  attributedConversions: number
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
