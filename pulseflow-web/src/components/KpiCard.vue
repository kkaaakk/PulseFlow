<script setup lang="ts">
defineProps<{
  label: string
  value: string
}>()
</script>

<template>
  <article>
    <span>{{ label }}</span>
    <strong>{{ value }}</strong>
  </article>
</template>

<style scoped>
article { display: grid; align-content: start; gap: 6px; min-width: 0; padding: 16px; }
span { color: var(--pf-muted); }
strong { font-size: 26px; font-weight: 700; line-height: 34px; letter-spacing: -.03em; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
@media (max-width: 760px) { article { padding: 10px 8px; } }
</style>
