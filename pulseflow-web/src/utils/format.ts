/**
 * 以 zh-CN 分组并按 fractionDigits 固定小数位；null、undefined 和 NaN 显示缺失占位符。
 */
export const formatNumber = (value: number | null | undefined, fractionDigits = 0) => {
  if (value === null || value === undefined || Number.isNaN(value)) return '—'
  return new Intl.NumberFormat('zh-CN', {
    maximumFractionDigits: fractionDigits,
    minimumFractionDigits: fractionDigits,
  }).format(value)
}

/**
 * 以人民币货币样式显示至多两位小数；缺失值和 NaN 使用占位符。
 */
export const formatCurrency = (value: number | null | undefined) => {
  if (value === null || value === undefined || Number.isNaN(value)) return '—'
  return new Intl.NumberFormat('zh-CN', {
    style: 'currency',
    currency: 'CNY',
    maximumFractionDigits: 2,
  }).format(value)
}

/**
 * 将零至一比例乘以一百并保留 digits 位小数，默认一位；缺失值和 NaN 使用占位符。
 */
export const formatPercent = (value: number | null | undefined, digits = 1) => {
  if (value === null || value === undefined || Number.isNaN(value)) return '—'
  return `${(value * 100).toFixed(digits)}%`
}

/**
 * 按上海时间显示年月日和时分；空值使用占位符，非法日期保留原始文本。
 */
export const formatDateTime = (value?: string | null) => {
  if (!value) return '—'
  const date = new Date(shanghaiTimestamp(value))
  if (Number.isNaN(date.getTime())) return value
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(date)
}

/**
 * 按上海时间显示年月日；空值使用占位符，非法日期保留原始文本。
 */
export const formatDate = (value?: string | null) => {
  if (!value) return '—'
  const date = new Date(shanghaiTimestamp(value))
  if (Number.isNaN(date.getTime())) return value
  return new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit' }).format(date)
}

/** Java LocalDateTime is a Shanghai wall time regardless of the browser timezone. */
export const shanghaiTimestamp = (value: string) =>
  Date.parse(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?$/.test(value) ? value + '+08:00' : value)

const names: Record<string, string> = {
  IN_APP: '站内信', PUSH: '推送', EMAIL: '邮件',
  SCHEDULED: '定时触发', DELAYED: '延时触发', EVENT: '事件触发',
  RETENTION: '留存', CONVERSION: '转化', ACTIVATION: '激活', BRANDING: '品牌推广',
  SUPERSEDED: '已替代', GENERATED: '待建稿', DRAFT_CREATED: '已建稿', CANCELLED: '已取消',
  CONTENT_VIEW: '内容浏览', ADD_CART: '加购', REMOVE_CART: '移出购物车', ORDER_PAID: '支付', CLICK: '点击',
  PENDING: '等待执行', RUNNING: '执行中', FAILED: '执行失败', DONE: '圈选结束',
  CLICK_LAST_TOUCH: '末次点击归因', SNAPSHOT: '预估快照', UNKNOWN: '未知', PROFILE: '画像规则',
}
export const businessLabel = (value?: string | null) => value ? names[value] ?? value : '—'

/** Mirrors CampaignDraftService.pickDailyLimit / pickWeeklyLimit. */
export const frequencyLabel = (cap?: { windowHours: number; maxTimes: number }) => {
  const daily = cap && cap.windowHours <= 24 ? cap.maxTimes : 3
  const campaign = cap && cap.windowHours > 24 && cap.windowHours <= 168 ? cap.maxTimes : 1
  const dailyLimit = daily === 1 ? '一次' : ` ${daily} 次`
  return `同一账号在上海自然日内跨活动最多${dailyLimit}。本活动每账号最多 ${campaign} 次（新预占续期 7 天）`
}
