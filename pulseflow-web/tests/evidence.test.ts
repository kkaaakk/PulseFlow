import { describe, expect, it } from 'vitest'

import type { Evidence } from '@/types/investigation'
import { summarizeEvidence } from '@/utils/evidence'

const currentPeriod = { fromInclusive: '2026-09-01T00:00:00Z', toExclusive: '2026-09-08T00:00:00Z' }
const baselinePeriod = { fromInclusive: '2026-08-24T00:00:00+08:00', toExclusive: '2026-08-31T00:00:00+08:00' }
const evidence: Evidence = {
  id: 'e-1', tool_name: 'compare_metric', source: 'campaign-facts',
  observation: 'CTR comparison rows=1: ALL current=0.10 baseline=0.20 absoluteDelta=-0.10 relativeDelta=-0.5 currentSampleSize=101 baselineSampleSize=200',
  query: { metric: 'CTR', currentPeriod, baselinePeriod, dimensions: [] },
  java_query_id: 'q-1', data_version: 'v1', collected_at: '2026-09-26T01:00:00Z', warnings: [], scope_version: 0,
}

describe('investigation evidence presentation', () => {
  it('keeps time periods, rates, percentage points, relative change and sample sizes distinct', () => {
    const summary = summarizeEvidence(evidence)
    expect(summary?.context).toEqual([
      { label: '本期', text: '2026/09/01 08:00:00 至 2026/09/08 08:00:00' },
      { label: '对照期', text: '2026/08/24 00:00:00 至 2026/08/31 00:00:00' },
    ])
    expect(summary?.table?.rows).toEqual([['全部', '10%', '20%', '-10 个百分点', '-50%', '101', '200']])
  })

  it('preserves true zeros and a missing relative change for a zero baseline', () => {
    const summary = summarizeEvidence({
      ...evidence,
      query: { ...evidence.query, metric: 'SENT' },
      observation: 'SENT comparison rows=1: ALL current=13 baseline=0 absoluteDelta=13 relativeDelta=None currentSampleSize=13 baselineSampleSize=0',
    })
    expect(summary?.table?.rows).toEqual([['全部', '13', '0', '+13', '—', '13', '0']])
  })

  it('does not present a server zero fallback as a measured rate or a comparison', () => {
    const summary = summarizeEvidence({
      ...evidence,
      observation: 'CTR comparison rows=1: ALL current=0 baseline=0.20 absoluteDelta=-0.20 relativeDelta=-1 currentSampleSize=0 baselineSampleSize=200',
    })
    expect(summary?.table).toMatchObject({
      rows: [['全部', '—', '20%', '—', '—', '0', '200']],
      hasZeroDenominator: true,
    })
    const grouped = summarizeEvidence({
      ...evidence, tool_name: 'breakdown_metric',
      query: { metric: 'CTR', timeRange: currentPeriod, dimension: 'CHANNEL' },
      observation: 'CTR rows=2: CHANNEL=PUSH value=0 sampleSize=0; CHANNEL=IN_APP value=0 sampleSize=20',
    })
    expect(grouped?.table).toMatchObject({
      rows: [['推送', '—', '0'], ['站内信', '0%', '20']],
      hasZeroDenominator: true,
    })
  })

  it('labels grouped metrics and keeps attribution records separate from unique people', () => {
    const grouped = summarizeEvidence({
      ...evidence, tool_name: 'breakdown_metric',
      query: { metric: 'CTR', timeRange: currentPeriod, dimension: 'CHANNEL' },
      observation: 'CTR rows=2: CHANNEL=PUSH value=0.05 sampleSize=100; CHANNEL=IN_APP value=0 sampleSize=20',
    })
    expect(grouped?.table?.rows).toEqual([['推送', '5%', '100'], ['站内信', '0%', '20']])
    const attribution = summarizeEvidence({
      ...evidence, tool_name: 'get_attribution_breakdown', source: 'attribution-record',
      query: { timeRange: currentPeriod, dimension: 'MODEL' },
      observation: 'attribution rows=1: MODEL=CLICK_LAST_TOUCH attributionCount=12 uniqueConverters=9',
    })
    expect(attribution?.table?.rows).toEqual([['末次点击归因', '12', '9']])
  })

  it('recognizes empty aggregate results without converting unknown text or partial rows', () => {
    expect(summarizeEvidence({ ...evidence, observation: 'CTR comparison rows=0: NO_DATA' })?.table?.rows).toEqual([])
    for (const item of [
      { ...evidence, observation: 'CTR comparison rows=2: ' + evidence.observation.split(': ')[1] },
      { ...evidence, observation: evidence.observation.replace('sampleSize', 'unrelated') + ' extra=1' },
      { ...evidence, observation: evidence.observation.replace('ALL', 'CHANNEL=PUSH') },
      { ...evidence, observation: evidence.observation.replace('CTR', 'SENT') },
      { ...evidence, query: { ...evidence.query, currentPeriod: null } },
      { ...evidence, query: undefined },
    ]) expect(summarizeEvidence(item)?.table).toBeUndefined()
  })
})
