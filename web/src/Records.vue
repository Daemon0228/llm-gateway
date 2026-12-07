<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, cents, time, useTask, type Call, type Ledger, type Page } from './api'

const props = defineProps<{ mode: 'logs' | 'ledger'; initialId: string }>()
defineEmits<{ openLedger: [id: string] }>()
const requestId = ref(props.initialId), calls = ref<Call[]>([]), entries = ref<Ledger[]>([])
const cursor = ref<string | null>(null)
const appliedId = ref(props.initialId)
const { busy, error, run } = useTask()
const ledger = computed(() => props.mode === 'ledger')
const owner: Record<number, string> = { 1: '部门', 2: '个人', 3: 'Key' }
const kinds: Record<string, string> = { ALLOCATE: '分配', ADJUST: '调整', RESERVE: '预扣', SETTLE: '结算', RELEASE: '释放' }
function load(append = false) {
  return run(async () => {
    const params = new URLSearchParams({ limit: '20' })
    if (append && cursor.value) params.set('cursor', cursor.value)
    const id = append ? appliedId.value : requestId.value.trim()
    if (id) params.set('requestId', id)
    if (ledger.value) {
      const page = await api<Page<Ledger>>('/api/ledger?' + params)
      cursor.value = page.nextCursor
      entries.value = append ? [...entries.value, ...page.items] : page.items
    } else {
      const page = await api<Page<Call>>('/api/logs?' + params)
      cursor.value = page.nextCursor
      calls.value = append ? [...calls.value, ...page.items] : page.items
    }
    appliedId.value = id
  })
}
onMounted(() => load())
</script>
<template>
  <header class="page-head"><div><h1>{{ ledger ? '额度流水' : '调用日志' }}</h1>
    <p>{{ ledger ? '检查与你有关的额度变动，可按一次请求查看各级流水。' : '按请求 ID 定位模型、状态、用量和实际费用。' }}</p></div></header>
  <form class="toolbar" @submit.prevent="load()">
    <label>请求 ID<input class="mono" v-model="requestId" placeholder="32 位请求 ID" maxlength="32" spellcheck="false"></label>
    <button class="primary" :disabled="busy">{{ busy ? '读取中…' : '查询' }}</button>
    <button type="button" class="secondary" :disabled="busy || !requestId" @click="requestId = ''; load()">清空筛选</button>
  </form>
  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
  <section class="panel">
    <div class="section-head"><h2>{{ ledger ? '额度变动明细' : '调用明细' }}</h2><span class="muted">时间按 UTC</span></div>
    <div class="table-wrap" tabindex="0">
      <table v-if="ledger"><thead><tr><th>发生时间</th><th>账户</th><th>类型</th><th>可用变化</th><th>冻结变化</th><th>可用余额</th><th>请求 ID</th></tr></thead>
        <tbody><tr v-for="row in entries" :key="row.id"><td>{{ time(row.createdAt) }}</td><td>{{ owner[row.ownerType] }} · {{ row.accountId }}</td><td>{{ kinds[row.type] ?? row.type }}</td><td>{{ cents(row.deltaAvailable) }}</td><td>{{ cents(row.deltaFrozen) }}</td><td>{{ cents(row.balanceAfter) }}</td><td class="mono">{{ row.requestId ?? '—' }}</td></tr></tbody>
      </table>
      <table v-else><thead><tr><th>发生时间 / 请求 ID</th><th>模型</th><th>状态</th><th>输入 / 输出</th><th>费用</th><th>延迟</th><th>流水</th></tr></thead>
        <tbody><tr v-for="row in calls" :key="row.id"><td>{{ time(row.createdAt) }}<small class="mono">{{ row.requestId }}</small></td><td><strong>{{ row.model }}</strong><small>渠道 {{ row.channelId ?? '—' }} · 重试 {{ row.retryCount }}</small></td><td><span class="tag" :class="row.statusCode < 400 ? 'healthy' : 'inactive'">{{ row.statusCode }}</span><small v-if="row.errorType">{{ row.errorType }}</small></td><td>{{ row.promptTokens }} / {{ row.completionTokens }}</td><td>{{ cents(row.cost) }}</td><td>{{ row.latencyMs }} ms</td><td><button class="text-button" @click="$emit('openLedger', row.requestId)">查看流水</button></td></tr></tbody>
      </table>
      <p v-if="(ledger ? entries : calls).length === 0" class="empty">{{ busy ? '正在读取记录…' : '没有匹配记录。可清空筛选查看最近的记录。' }}</p>
    </div>
    <div class="pagination"><span>已显示 {{ (ledger ? entries : calls).length }} 条</span><button v-if="cursor" class="secondary" :disabled="busy" @click="load(true)">{{ busy ? '读取中…' : '加载更多' }}</button></div>
  </section>
</template>
