import type { Evidence } from '@/types/investigation'
import { businessLabel } from '@/utils/format'

const METRICS = {
  SENT: '发送尝试任务数',
  DELIVERED: '成功发送任务数',
  CLICKS: '有效点击人数',
  CONVERSIONS: '归因转化人数',
  CTR: '点击率',
  CONVERSION_RATE: '点击后归因转化率',
  ATTRIBUTED_CONVERSIONS: '归因记录数',
} as const

const SOURCES: Record<string, string> = {
  'campaign-facts': '活动聚合数据',
  'campaign-summary': '活动表现汇总',
  'attribution-record': '归因记录',
  'audience-preview': '人群预估',
}

const DIMENSIONS: Record<string, string> = { CHANNEL: '触达渠道', CAMPAIGN: '活动', DAY: '日期', MODEL: '归因模型' }
const DECIMAL = '[+-]?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?'
const VALUE = `(${DECIMAL})`
const COUNT = '(\\d+)'
const GROUP = '(ALL|(?:CHANNEL|CAMPAIGN|DAY|MODEL)=[A-Z0-9_-]+)'

// Exact wire formats emitted by pulseflow_agent/agent/observations.py.
const QUERY_ROW = new RegExp(`^${GROUP} value=${VALUE} sampleSize=${COUNT}$`)
const COMPARE_ROW = new RegExp(`^${GROUP} current=${VALUE} baseline=${VALUE} absoluteDelta=${VALUE} relativeDelta=(${DECIMAL}|None) currentSampleSize=${COUNT} baselineSampleSize=${COUNT}$`)
const ATTRIBUTION_ROW = new RegExp(`^${GROUP} attributionCount=${COUNT} uniqueConverters=${COUNT}$`)
const NUMBER = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 })
const CHANGE = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2, signDisplay: 'exceptZero' })
const TIME = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
})
const AWARE_TIME = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/

interface EvidenceSummary {
  title: string
  context: { label: string; text: string }[]
  table?: { headers: string[]; rows: string[][]; hasZeroDenominator?: boolean }
}

export const evidenceSourceLabel = (source: string) => Object.hasOwn(SOURCES, source) ? SOURCES[source] : source

function period(value: unknown) {
  if (!value || typeof value !== 'object' || !('fromInclusive' in value) || !('toExclusive' in value)) return
  const { fromInclusive, toExclusive } = value
  if (typeof fromInclusive !== 'string' || typeof toExclusive !== 'string'
    || !AWARE_TIME.test(fromInclusive) || !AWARE_TIME.test(toExclusive)) return
  const start = Date.parse(fromInclusive)
  const end = Date.parse(toExclusive)
  if (!Number.isFinite(start) || !Number.isFinite(end) || start >= end) return
  return `${TIME.format(start)} 至 ${TIME.format(end)}`
}

function groupLabel(group: string, dimension: unknown) {
  if (group === 'ALL') return dimension == null ? '全部' : undefined
  const [key, value] = group.split('=')
  if (key !== dimension || !Object.hasOwn(DIMENSIONS, key)) return
  if (value === 'NULL') return '未标记'
  if (key === 'CHANNEL' && ['IN_APP', 'PUSH', 'EMAIL'].includes(value)) return businessLabel(value)
  if (key === 'MODEL' && value === 'CLICK_LAST_TOUCH') return businessLabel(value)
  if (key === 'CAMPAIGN' && /^[1-9]\d{0,18}$/.test(value)) return `活动 #${value}`
  if (key === 'DAY' && /^\d{4}-\d{2}-\d{2}$/.test(value)) return value
}

function describeFilters(filters: unknown) {
  if (!Array.isArray(filters)) return []
  const descriptions: string[] = []
  for (const filter of filters) {
    if (!filter || !Array.isArray(filter.values) || !filter.values.length) continue
    if (filter.field === 'CHANNEL' && filter.values.every((value: unknown) => ['IN_APP', 'PUSH', 'EMAIL'].includes(String(value)))) {
      descriptions.push(`渠道 ${filter.values.map(businessLabel).join('、')}`)
    } else if (filter.field === 'CAMPAIGN_ID' && filter.values.every((value: unknown) => typeof value === 'string' && /^[1-9]\d{0,18}$/.test(value))) {
      descriptions.push(`活动 ${filter.values.map((value: string) => `#${value}`).join('、')}`)
    }
  }
  return descriptions
}

export function summarizeEvidence({ tool_name, query, observation, source }: Evidence): EvidenceSummary | undefined {
  const compare = tool_name === 'compare_metric'
  const attribution = tool_name === 'get_attribution_breakdown'
  const metricQuery = compare || tool_name === 'query_metric' || tool_name === 'breakdown_metric'
  if (!query || !(metricQuery || attribution)) return

  const metric = query.metric as keyof typeof METRICS
  if (!attribution && (typeof metric !== 'string' || !Object.hasOwn(METRICS, metric))) return
  const title = attribution ? '归因分组统计' : METRICS[metric]
  const dimension = Array.isArray(query.dimensions) ? query.dimensions[0] : query.dimension
  const context: EvidenceSummary['context'] = []
  const mainPeriod = period(compare ? query.currentPeriod : query.timeRange)
  const baseline = period(query.baselinePeriod)
  if (mainPeriod) context.push({ label: compare ? '本期' : '统计期间', text: mainPeriod })
  if (compare && baseline) context.push({ label: '对照期', text: baseline })
  if (typeof dimension === 'string' && Object.hasOwn(DIMENSIONS, dimension)) {
    context.push({ label: '分组', text: DIMENSIONS[dimension] })
  }
  const filters = describeFilters(query.filters)
  if (filters.length) context.push({ label: '筛选', text: filters.join(' · ') })
  const summary: EvidenceSummary = { title, context }
  if (!mainPeriod || (compare && !baseline) || source !== (attribution ? 'attribution-record' : 'campaign-facts')) return summary

  // Match the entire result and every row. Any format drift falls back to the original evidence.
  const header = attribution ? 'attribution' : compare ? `${metric} comparison` : metric
  const match = new RegExp(`^${header} rows=(\\d+): ([^\\r\\n]+)$`).exec(observation)
  if (!match || match[0] !== observation) return summary
  const size = Number(match[1])
  const headers = attribution ? ['分组', '归因记录数', '去重归因转化人数'] : compare
    ? ['分组', '本期', '对照期', '差值', '相对变化', '本期样本量', '对照期样本量']
    : ['分组', title, '样本量']
  const rows: string[][] = []
  if (size === 0 && match[2] === 'NO_DATA') return { ...summary, table: { headers, rows } }
  const entries = match[2].split('; ')
  if (!size || size > 100 || entries.length !== size) return summary
  const ratio = metric === 'CTR' || metric === 'CONVERSION_RATE'
  const rowPattern = attribution ? ATTRIBUTION_ROW : compare ? COMPARE_ROW : QUERY_ROW
  let hasZeroDenominator = false

  for (const entry of entries) {
    const parsed = rowPattern.exec(entry)
    if (!parsed) return summary
    const [, group, ...fields] = parsed
    const groupName = groupLabel(group, dimension)
    if (!groupName) return summary
    const values = fields.map(Number)
    const samples = compare ? values.slice(4) : values.slice(attribution ? 0 : 1)
    if (!samples.every(n => Number.isSafeInteger(n) && n >= 0)) return summary
    if (!attribution && !values.slice(0, compare ? 3 : 1).every(n => ratio ? Number.isFinite(n * 100) : Number.isSafeInteger(n))) return summary
    if (compare && fields[3] !== 'None' && !Number.isFinite(values[3] * 100)) return summary
    const canCompare = !ratio || samples.every(sample => sample > 0)
    if (!canCompare) hasZeroDenominator = true
    const amount = (n: number, sample: number) => {
      if (!ratio) return NUMBER.format(n)
      return sample > 0 ? `${NUMBER.format(n * 100)}%` : '—'
    }
    if (attribution) rows.push([groupName, ...samples.map(n => NUMBER.format(n))])
    else if (compare) {
      const delta = ratio ? `${CHANGE.format(values[2] * 100)} 个百分点` : CHANGE.format(values[2])
      const relative = !canCompare || fields[3] === 'None' ? '—' : `${CHANGE.format(values[3] * 100)}%`
      rows.push([groupName, amount(values[0], samples[0]), amount(values[1], samples[1]), canCompare ? delta : '—', relative, ...samples.map(n => NUMBER.format(n))])
    } else rows.push([groupName, amount(values[0], samples[0]), NUMBER.format(samples[0])])
  }
  return { ...summary, table: { headers, rows, hasZeroDenominator } }
}
