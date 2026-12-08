<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, cents, signedCents, time, useTask, type Call, type Ledger, type Money, type Page } from './api'

const props = defineProps<{ mode: 'logs' | 'ledger'; initialId: string }>()
defineEmits<{ openLedger: [id: string] }>()
const requestId = ref(props.initialId), calls = ref<Call[]>([]), entries = ref<Ledger[]>([])
const cursor = ref<string | null>(null)
const appliedId = ref(props.initialId)
const { busy, error, run } = useTask()

const ledger = computed(() => props.mode === 'ledger')
const owner: Record<number, string> = { 1: '部门', 2: '个人', 3: 'Key' }
const kinds: Record<string, string> = { ALLOCATE: '分配', ADJUST: '调整', REBALANCE: '分片归集', RESERVE: '预扣', SETTLE: '结算', RELEASE: '释放' }

function deltaClass(value: Money) {
  try {
    const n = BigInt(value)
    return n > 0n ? 'delta-pos' : n < 0n ? 'delta-neg' : 'muted'
  } catch {
    return ''
  }
}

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
  <header class="page-head">
    <div>
      <h1>{{ ledger ? '额度流水' : '调用日志' }}</h1>
      <p>{{ ledger ? '核查与当前账号关联的预扣、结算、释放与预算调整流水。' : '按 32 位请求 ID 追踪模型转发状态、Token 用量、重试次数与实扣金额。' }}</p>
    </div>
  </header>

  <form class="toolbar" @submit.prevent="load()">
    <div class="field" style="flex: 1 1 20rem; max-width: 28rem;">
      <label>请求 ID<input class="mono" v-model="requestId" placeholder="输入 32 位十六进制请求 ID 精确检索" maxlength="32" spellcheck="false"></label>
    </div>
    <button class="primary" :disabled="busy">{{ busy ? '读取中…' : '查询' }}</button>
    <button type="button" class="secondary" :disabled="busy || !requestId" @click="requestId = ''; load()">清空筛选</button>
    <span class="muted">游标按 (时间, ID) 稳定倒序</span>
  </form>

  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>

  <section class="panel">
    <div class="section-head">
      <h2>{{ ledger ? '额度变动明细' : '调用明细' }}</h2>
      <span class="muted">时间戳均为 UTC</span>
    </div>
    <div class="table-wrap" tabindex="0">
      <table v-if="ledger">
        <thead>
          <tr>
            <th>发生时间</th>
            <th>账户层级</th>
            <th>流水类型</th>
            <th>可用额度变化</th>
            <th>冻结额度变化</th>
            <th>变动后可用余额</th>
            <th>请求 ID / 操作人</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in entries" :key="row.id">
            <td>{{ time(row.createdAt) }}</td>
            <td><strong>{{ owner[row.ownerType] }} · {{ row.accountId }}</strong></td>
            <td>{{ kinds[row.type] ?? row.type }}</td>
            <td :class="deltaClass(row.deltaAvailable)">{{ signedCents(row.deltaAvailable) }}</td>
            <td :class="deltaClass(row.deltaFrozen)">{{ signedCents(row.deltaFrozen) }}</td>
            <td><strong>{{ cents(row.balanceAfter) }}</strong></td>
            <td class="mono">{{ row.requestId ?? (row.operator ? '操作人: ' + row.operator : '-') }}</td>
          </tr>
        </tbody>
      </table>

      <table v-else>
        <thead>
          <tr>
            <th>发生时间 / 请求 ID</th>
            <th>模型与渠道</th>
            <th>状态</th>
            <th>输入 / 输出 Token</th>
            <th>实扣费用</th>
            <th>耗时</th>
            <th>账务追溯</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in calls" :key="row.id">
            <td>
              {{ time(row.createdAt) }}
              <small class="mono">{{ row.requestId }}</small>
            </td>
            <td>
              <strong>{{ row.model }}</strong>
              <small>渠道 {{ row.channelId ?? '-' }} · 重试 {{ row.retryCount }}</small>
            </td>
            <td>
              <span class="status-pill" :class="row.statusCode < 400 ? 'healthy' : 'inactive'">{{ row.statusCode }}</span>
              <small v-if="row.errorType">{{ row.errorType }}</small>
            </td>
            <td>{{ row.promptTokens.toLocaleString() }} / {{ row.completionTokens.toLocaleString() }}</td>
            <td><strong>{{ cents(row.cost) }}</strong></td>
            <td>{{ row.latencyMs.toLocaleString() }} ms</td>
            <td><button class="text-button" @click="$emit('openLedger', row.requestId)">查看流水</button></td>
          </tr>
        </tbody>
      </table>

      <p v-if="(ledger ? entries : calls).length === 0" class="empty">{{ busy ? '正在读取记录…' : '没有匹配的记录。可清空请求 ID 筛选查看最新流水或日志。' }}</p>
    </div>
    <div class="pagination">
      <span>当前已加载 {{ (ledger ? entries : calls).length }} 条记录</span>
      <button v-if="cursor" class="secondary" :disabled="busy" @click="load(true)">{{ busy ? '读取中…' : '加载更多' }}</button>
    </div>
  </section>
</template>
