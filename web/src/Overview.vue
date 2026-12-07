<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, cents, day, useTask, type Usage } from './api'

defineEmits<{ openLogs: [] }>()
const rows = ref<Usage[]>([])
const to = ref(day()), from = ref(new Date(Date.now() - 6 * 86400000).toISOString().slice(0, 10))
const { busy, error, run } = useTask()

const total = computed(() => rows.value.reduce((a, row) => ({
  calls: a.calls + row.calls,
  prompt: a.prompt + row.promptTokens,
  output: a.output + row.completionTokens,
  cached: a.cached + row.cachedTokens,
  cost: a.cost + BigInt(row.cost)
}), { calls: 0, prompt: 0, output: 0, cached: 0, cost: 0n }))

const bars = computed(() => {
  const days = new Map<string, { prompt: number; output: number }>()
  for (const row of rows.value) {
    const prev = days.get(row.day) ?? { prompt: 0, output: 0 }
    days.set(row.day, { prompt: prev.prompt + row.promptTokens, output: prev.output + row.completionTokens })
  }
  return [...days].map(([date, item]) => ({
    date,
    prompt: item.prompt,
    output: item.output,
    tokens: item.prompt + item.output,
  }))
})

const max = computed(() => Math.max(1, ...bars.value.map(bar => bar.tokens)))
const load = () => run(async () => {
  rows.value = await api<Usage[]>('/api/stats/usage?' + new URLSearchParams({ from: from.value, to: to.value }))
})
onMounted(load)
</script>

<template>
  <header class="page-head">
    <div>
      <h1>用量总览</h1>
      <p>按日期和模型查看当前账号的调用量、缓存命中与结算费用。</p>
    </div>
    <button class="secondary" @click="$emit('openLogs')">查看调用日志</button>
  </header>

  <form class="toolbar" @submit.prevent="load">
    <div class="field">
      <label>开始日期<input v-model="from" type="date" required></label>
    </div>
    <div class="field">
      <label>结束日期<input v-model="to" type="date" required></label>
    </div>
    <button class="primary" :disabled="busy">{{ busy ? '查询中…' : '查询用量' }}</button>
    <span class="muted">统计口径为 UTC 自然日</span>
  </form>

  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>

  <div class="stats" aria-label="合计">
    <div>
      <span>调用次数</span>
      <strong>{{ total.calls.toLocaleString() }}</strong>
      <small>成功与失败日志汇总</small>
    </div>
    <div>
      <span>输入 Token</span>
      <strong>{{ total.prompt.toLocaleString() }}</strong>
      <small>含缓存命中 {{ total.cached.toLocaleString() }}</small>
    </div>
    <div>
      <span>输出 Token</span>
      <strong>{{ total.output.toLocaleString() }}</strong>
      <small>合计 {{ (total.prompt + total.output).toLocaleString() }} Token</small>
    </div>
    <div>
      <span>调用费用</span>
      <strong>{{ cents(total.cost.toString()) }}</strong>
      <small>按微元整数精确结算</small>
    </div>
  </div>

  <section class="panel" aria-labelledby="chart-title">
    <div class="section-head">
      <div>
        <h2 id="chart-title">每日 Token 构成</h2>
        <p>分段展示每日输入与输出 Token 总量，缓存命中包含在输入部分中。</p>
      </div>
      <div class="chart-legend" aria-hidden="true">
        <span class="legend-item"><span class="legend-swatch prompt"></span>输入</span>
        <span class="legend-item"><span class="legend-swatch output"></span>输出</span>
      </div>
    </div>
    <p v-if="!bars.length" class="empty">{{ busy ? '正在读取用量…' : '所选日期范围内暂无调用记录。使用网关 Key 发起请求后，Token 与费用明细会在此展示。' }}</p>
    <div v-else class="bars">
      <div v-for="bar in bars" :key="bar.date" class="bar-row">
        <time>{{ bar.date }}</time>
        <div class="bar-track" :title="`输入 ${bar.prompt.toLocaleString()} / 输出 ${bar.output.toLocaleString()}`">
          <span class="bar-seg-prompt" :style="{ width: (bar.prompt / max * 100) + '%' }"></span>
          <span class="bar-seg-output" :style="{ width: (bar.output / max * 100) + '%' }"></span>
        </div>
        <strong>{{ bar.tokens.toLocaleString() }}</strong>
      </div>
    </div>
  </section>

  <section class="panel" aria-labelledby="model-title">
    <div class="section-head">
      <h2 id="model-title">按日与模型明细</h2>
      <span class="muted">共 {{ rows.length }} 条分组汇总</span>
    </div>
    <div class="table-wrap" tabindex="0">
      <table>
        <thead>
          <tr>
            <th>日期</th>
            <th>模型</th>
            <th>调用次数</th>
            <th>输入 / 输出 Token</th>
            <th>缓存命中</th>
            <th>结算费用</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.day + row.model">
            <td>{{ row.day }}</td>
            <td><strong>{{ row.model }}</strong></td>
            <td>{{ row.calls.toLocaleString() }}</td>
            <td>{{ row.promptTokens.toLocaleString() }} / {{ row.completionTokens.toLocaleString() }}</td>
            <td>{{ row.cachedTokens.toLocaleString() }}</td>
            <td><strong>{{ cents(row.cost) }}</strong></td>
          </tr>
        </tbody>
      </table>
      <p v-if="!rows.length" class="empty">暂无按日与模型的分组明细。</p>
    </div>
  </section>
</template>
