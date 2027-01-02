<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts'

import type { TrendPoint } from '@/types/api'

const props = withDefaults(defineProps<{
  points: TrendPoint[]
  color?: string
  area?: boolean
  percent?: boolean
  smooth?: boolean
  compact?: boolean
}>(), {
  color: '#245bd7',
  area: false,
  percent: false,
  smooth: true,
})

const chartElement = ref<HTMLElement>()
let chart: echarts.ECharts | undefined
let observer: InstanceType<typeof window.ResizeObserver> | undefined

/**
 * 在容器就绪后按需初始化 ECharts，根据 points 和展示属性覆盖趋势图配置；复用已有实例。
 */
const render = () => {
  if (!chartElement.value?.clientWidth || !chartElement.value.clientHeight) return
  if (!chart) chart = echarts.init(chartElement.value)
  chart.setOption({
    animation: false,
    grid: props.compact
      ? { top: 8, right: 4, bottom: 2, left: 4 }
      : { top: 14, right: 12, bottom: 6, left: 8, containLabel: true },
    tooltip: {
      trigger: 'axis',
      backgroundColor: '#17213e',
      borderWidth: 0,
      textStyle: { color: '#fff', fontSize: 12 },
      /**
       * 按 percent 属性将提示框数值格式化为一位小数百分比或中文分组数字。
       */
      valueFormatter: (value: unknown) => props.percent ? `${(Number(value) * 100).toFixed(1)}%` : new Intl.NumberFormat('zh-CN').format(Number(value)),
    },
    xAxis: {
      show: !props.compact,
      type: 'category',
      boundaryGap: false,
      data: props.points.map((point) => point.label),
      axisLine: { lineStyle: { color: '#e2e7f0' } },
      axisTick: { show: false },
      axisLabel: { color: '#535e70', fontSize: 12, hideOverlap: true, interval: props.points.length > 12 ? 2 : 'auto' },
    },
    yAxis: {
      show: !props.compact,
      type: 'value',
      min: props.percent ? 0 : undefined,
      axisLine: { show: false },
      axisTick: { show: false },
      splitLine: { lineStyle: { color: '#e4e7ed' } },
      axisLabel: { color: '#535e70', fontSize: 12, /** 格式化纵轴刻度：比例显示整数百分比，普通数值使用 K 或 M 简写。 */ formatter: (value: number) => props.percent ? `${(value * 100).toFixed(0)}%` : compactNumber(value) },
    },
    series: [{
      type: 'line',
      data: props.points.map((point) => point.value),
      smooth: props.smooth,
      symbol: props.compact || props.points.length > 12 ? 'none' : 'circle',
      symbolSize: 6,
      lineStyle: { width: 2, color: props.color },
      itemStyle: { color: props.color, borderColor: '#fff', borderWidth: 2 },
      areaStyle: props.area ? { color: props.color, opacity: .12 } : undefined,
    }],
  }, true)
}

/**
 * 按绝对值将百万与千级数值格式化为 M、K 简写，较小数值原样转为文本。
 */
const compactNumber = (value: number) => {
  if (Math.abs(value) >= 1_000_000) return `${(value / 1_000_000).toFixed(1)}M`
  if (Math.abs(value) >= 1_000) return `${Math.round(value / 1_000)}K`
  return String(value)
}

onMounted(async () => {
  await nextTick()
  if (!chartElement.value) return
  render()
  observer = new window.ResizeObserver(() => {
    if (chart) chart.resize()
    else render()
  })
  observer.observe(chartElement.value)
})
watch(() => [props.points, props.color, props.area, props.percent, props.smooth, props.compact], render, { deep: true })
onBeforeUnmount(() => {
  observer?.disconnect()
  chart?.dispose()
})
</script>

<template>
  <div ref="chartElement" class="chart-canvas" aria-label="趋势图" />
</template>
