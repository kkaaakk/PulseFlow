import type { AudienceCondition } from '@/types/investigation'

const OPERATOR_LABELS: Record<string, string> = {
  EQ: '等于', GT: '大于', GTE: '至少', LT: '少于', LTE: '至多',
}

export function conditionText({ field, operator, value }: AudienceCondition): string {
  const label = OPERATOR_LABELS[operator] ?? operator
  if (field === 'activeDays7d') return `近 7 天活跃${label} ${String(value)} 天`
  if (field === 'orderCount30d') return `近 30 天支付订单${label} ${String(value)}`
  return `${field} ${label} ${String(value)}`
}
