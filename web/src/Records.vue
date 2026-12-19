<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { api, cents, signedCents, time, traceUrl, useTask, type Attempt, type Call, type Ledger, type Money, type Page } from './api'

const props = defineProps<{ mode: 'logs' | 'ledger'; initialId: string }>()
defineEmits<{ openLedger: [id: string] }>()
const requestId = ref(props.initialId), calls = ref<Call[]>([]), entries = ref<Ledger[]>([])
const cursor = ref<string | null>(null)
const appliedId = ref(props.initialId)
const expandedAttempts = reactive<Record<string, Attempt[] | 'loading' | 'error'>>({})
const { busy, error, run } = useTask()

const ledger = computed(() => props.mode === 'ledger')
const owner: Record<number, string> = { 1: '部门', 2: '个人', 3: 'Key' }
const kinds: Record<string, string> = { ALLOCATE: '分配', ADJUST: '调整', REBALANCE: '分片归集', RESERVE: '预扣', SETTLE: '结算', RELEASE: '释放' }
const attemptLabels: Record<string, string> = {
  DISPATCHING: '外呼中',
  SUCCEEDED: '成功',
  RETRYABLE_ERROR: '可重试错误',
  CLIENT_ERROR: '客户端拒绝',
  STREAM_ABORTED: '流式中断',
  UNKNOWN_OUTCOME: '结果未知(待核)',
}

async function toggleAttempts(id: string) {
  if (expandedAttempts[id] !== undefined) {
    delete expandedAttempts[id]
    return
  }
  expandedAttempts[id] = 'loading'
  try {
    expandedAttempts[id] = await api<Attempt[]>(`/api/logs/${id}/attempts`)
  } catch {
    expandedAttempts[id] = 'error'
  }
}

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
            <th>Token (入/出)</th>
            <th>费用</th>
            <th>耗时</th>
            <th>追溯</th>
          </tr>
        </thead>
        <tbody>
          <template v-for="row in calls" :key="row.id">
            <tr>
              <td>
                {{ time(row.createdAt) }}
                <small class="mono" style="max-width: 11.5rem; overflow: hidden; text-overflow: ellipsis;" :title="row.requestId">{{ row.requestId }}</small>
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
              <td style="white-space: normal;">
                <div style="display: flex; flex-wrap: wrap; gap: 0.25rem 0.45rem; align-items: center;">
                  <button class="text-button" style="padding: 2px 6px;" @click="$emit('openLedger', row.requestId)">流水</button>
                  <button class="text-button" style="padding: 2px 6px;" @click="toggleAttempts(row.requestId)">
                    {{ expandedAttempts[row.requestId] ? '收起尝试' : '上游尝试' }}
                  </button>
                  <a v-if="row.traceId" :href="traceUrl(row.traceId)" target="_blank" rel="noopener noreferrer"
                     class="text-button" style="padding: 2px 6px; text-decoration: none; display: inline-flex; align-items: center;">查看 Trace</a>
                </div>
              </td>
            </tr>
            <tr v-if="expandedAttempts[row.requestId]">
              <td colspan="7" style="white-space: normal; background: rgba(128,128,128,0.06); padding: 0.6rem 0.9rem;">
                <span v-if="expandedAttempts[row.requestId] === 'loading'" class="muted">正在加载上游尝试记录…</span>
                <span v-else-if="expandedAttempts[row.requestId] === 'error'" class="feedback error">加载上游尝试记录失败。</span>
                <span v-else-if="(expandedAttempts[row.requestId] as Attempt[]).length === 0" class="muted">该请求未产生上游外呼（在鉴权、限流或预扣阶段已结束）。</span>
                <div v-else style="display: grid; gap: 0.35rem; font-size: 0.85rem;">
                  <div v-for="att in (expandedAttempts[row.requestId] as Attempt[])" :key="att.attemptId"
                       style="display: flex; flex-wrap: wrap; gap: 0.75rem; align-items: center;">
                    <strong class="mono">#{{ att.attemptNo }}</strong>
                    <span>渠道 {{ att.channelId }}</span>
                    <span class="status-pill" :class="att.status === 'SUCCEEDED' ? 'healthy' : 'inactive'">
                      {{ attemptLabels[att.status] ?? att.status }}
                    </span>
                    <span v-if="att.httpStatus">HTTP {{ att.httpStatus }}</span>
                    <span v-if="att.errorType" class="muted">{{ att.errorType }}</span>
                    <span v-if="att.upstreamRequestId" class="mono muted">上游 ID: {{ att.upstreamRequestId }}</span>
                    <span>{{ att.latencyMs != null ? att.latencyMs + ' ms' : '-' }}</span>
                    <span v-if="att.ttftMs != null" class="muted">TTFT {{ att.ttftMs }} ms</span>
                    <span>Token {{ att.promptTokens }}/{{ att.completionTokens }}</span>
                  </div>
                </div>
              </td>
            </tr>
          </template>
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
