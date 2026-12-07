<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, cents, day, useTask, type Usage } from './api'

defineEmits<{ openLogs: [] }>()
const rows = ref<Usage[]>([])
const to = ref(day()), from = ref(new Date(Date.now() - 6 * 86400000).toISOString().slice(0, 10))
const { busy, error, run } = useTask()
const total = computed(() => rows.value.reduce((a, row) => ({
  calls: a.calls + row.calls, prompt: a.prompt + row.promptTokens,
  output: a.output + row.completionTokens, cached: a.cached + row.cachedTokens,
  cost: a.cost + BigInt(row.cost)
}), { calls: 0, prompt: 0, output: 0, cached: 0, cost: 0n }))
const bars = computed(() => {
  const days = new Map<string, number>()
  for (const row of rows.value) days.set(row.day, (days.get(row.day) ?? 0) + row.promptTokens + row.completionTokens)
  return [...days].map(([date, tokens]) => ({ date, tokens }))
})
const max = computed(() => Math.max(1, ...bars.value.map(bar => bar.tokens)))
const load = () => run(async () => {
  rows.value = await api<Usage[]>('/api/stats/usage?' + new URLSearchParams({ from: from.value, to: to.value }))
})
onMounted(load)
</script>
<template>
  <header class="page-head"><div><h1>用量总览</h1><p>按日期和模型查看当前账号的调用与费用。</p></div>
    <button class="secondary" @click="$emit('openLogs')">查看调用日志</button>
  </header>
  <form class="toolbar" @submit.prevent="load">
    <label>开始日期<input v-model="from" type="date" required></label>
    <label>结束日期<input v-model="to" type="date" required></label>
    <button class="primary" :disabled="busy">{{ busy ? '查询中…' : '查询用量' }}</button>
    <span class="muted">日期按 UTC</span>
  </form>
  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
  <div class="stats" aria-label="合计">
    <div><span>调用记录</span><strong>{{ total.calls.toLocaleString() }}</strong></div>
    <div><span>输入 Token</span><strong>{{ total.prompt.toLocaleString() }}</strong></div>
    <div><span>输出 Token</span><strong>{{ total.output.toLocaleString() }}</strong></div>
    <div><span>调用费用</span><strong>{{ cents(total.cost.toString()) }}</strong></div>
  </div>
  <section class="panel chart-panel" aria-labelledby="chart-title">
    <div class="section-head"><div><h2 id="chart-title">每日 Token 用量</h2><p>输入与输出合计，缓存命中包含在输入中。</p></div><span class="tag">缓存命中 {{ total.cached.toLocaleString() }}</span></div>
    <p v-if="!bars.length" class="empty">{{ busy ? '正在读取用量…' : '这个日期范围内没有调用。发起一次模型请求后，费用和 Token 会在这里出现。' }}</p>
    <div v-else class="bars">
      <div v-for="bar in bars" :key="bar.date" class="bar-row">
        <time>{{ bar.date }}</time><div class="bar-track"><span :style="{ width: (bar.tokens / max * 100) + '%' }"></span></div>
        <strong>{{ bar.tokens.toLocaleString() }}</strong>
      </div>
    </div>
  </section>
  <section class="panel" aria-labelledby="model-title">
    <div class="section-head"><h2 id="model-title">按日与模型</h2></div>
    <div class="table-wrap" tabindex="0">
      <table><thead><tr><th>日期</th><th>模型</th><th>调用</th><th>输入 / 输出</th><th>缓存命中</th><th>费用</th></tr></thead>
        <tbody><tr v-for="row in rows" :key="row.day + row.model"><td>{{ row.day }}</td><td><strong>{{ row.model }}</strong></td><td>{{ row.calls }}</td><td>{{ row.promptTokens }} / {{ row.completionTokens }}</td><td>{{ row.cachedTokens }}</td><td>{{ cents(row.cost) }}</td></tr></tbody>
      </table>
      <p v-if="!rows.length" class="empty">暂无明细。</p>
    </div>
  </section>
</template>
