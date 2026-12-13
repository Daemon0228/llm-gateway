<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { cents, useTask } from './api'
import { BATCH_POLL_INTERVAL, batchRetryDelay, isTransientBatchStatus } from './batchPolling'

import { answers, answerText, failedQuestions, mergePolledResults, resultsCsv,
         type BatchJob as Job, type BatchSummary, type Draft } from './batchResults'

interface HistoryPage { items: BatchSummary[]; nextCursor: string | null }

class BatchRequestError extends Error {
  constructor(message: string, readonly retryable: boolean) { super(message) }
}

const props = defineProps<{ initialKey: string; lastId: string }>()
const emit = defineEmits<{ openLedger: [id: string]; remember: [id: string]; openKeys: [] }>()
const { busy, error, notice, run } = useTask()
const key = ref(props.initialKey), model = ref(''), models = ref<string[]>([]), prompts = ref('')
const lookup = ref(Boolean(props.lastId && !props.initialKey)), jobId = ref(props.lastId)
const job = ref<Job | null>(null), confirmCancel = ref(false)
const draft = ref<Draft | null>(null)
const filter = ref('all')
const retryLines = computed(() => job.value ? failedQuestions(job.value, draft.value) : [])
const rows = computed(() => {
  if (!job.value) return []
  return answers(job.value, draft.value).filter(({ item }) =>
    filter.value === 'all' || filter.value === item.status
    || (filter.value === 'open' && ['PENDING', 'RUNNING'].includes(item.status)))
})
const history = ref<BatchSummary[] | null>(null), nextCursor = ref<string | null>(null)
const lines = computed(() => prompts.value.split(/\r?\n/).map(line => line.trim()).filter(Boolean))
const pending = computed(() => job.value?.items.filter(i => i.status === 'PENDING').length ?? 0)
const active = computed(() => job.value?.items.filter(i => i.status === 'RUNNING').length ?? 0)
const done = computed(() => (job.value?.total ?? 0) - pending.value - active.value)
const states: Record<string, string> = {
  RUNNING: '执行中', PENDING: '等待中', SUCCEEDED: '成功', FAILED: '失败', CANCELLED: '已取消',
  COMPLETED: '全部完成', PARTIAL: '有请求失败',
}
const errors: Record<string, string> = {
  invalid_api_key: 'Key 无效或已停用，请检查后重试。', expired_api_key: 'Key 已过期，请更换后重试。',
  batch_not_found: '未找到该批次，请核对批次 ID 与 Key 所属账号。', model_not_allowed: '当前 Key 无权调用该模型。',
  price_unavailable: '模型尚未定价', rate_limit_exceeded: '超过速率限制', no_available_channel: '暂无可用渠道',
  upstream_timeout: '上游超时', upstream_error: '上游返回错误', upstream_io: '上游连接中断',
  insufficient_department_quota: '部门额度不足', insufficient_user_quota: '个人额度不足',
  insufficient_key_quota: 'Key 额度不足', billing_closed: '预扣已关闭', database_unavailable: '数据库暂不可用，请稍后重试。',
}
let idem = crypto.randomUUID()
let timer: ReturnType<typeof setTimeout> | undefined
const retrying = ref(false)
const missingReceipt = ref(false), awaitingFirstRead = ref(false)
let pollFailures = 0
const controller = new AbortController()
function newSubmission() {
  idem = crypto.randomUUID()
  missingReceipt.value = false
}
watch([model, prompts, key], newSubmission)
watch(key, () => {
  draft.value = null
  models.value = []; model.value = ''; error.value = ''
  history.value = null; nextCursor.value = null
})
onBeforeUnmount(() => { clearTimeout(timer); controller.abort() })
onMounted(() => { if (props.initialKey) loadModels() })

async function request<T>(path: string, body?: object, idempotencyKey?: string,
                          signal = controller.signal): Promise<T> {
  const headers: Record<string, string> = { Authorization: 'Bearer ' + key.value.trim() }
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey
  if (body) headers['Content-Type'] = 'application/json'
  let response: Response
  try {
    response = await fetch('/v1/' + path, { method: body ? 'POST' : 'GET', headers,
      body: body ? JSON.stringify(body) : undefined, signal, cache: 'no-store' })
  } catch (cause) {
    if (controller.signal.aborted) throw cause
    throw new BatchRequestError('暂时无法连接网关，请稍后重试。', true)
  }
  const data = await response.json().catch(() => null)
  if (!response.ok || !data || (idempotencyKey && !/^[a-f0-9]{32}$/.test(data.id))) {
    throw new BatchRequestError(errors[data?.error?.code] ?? (response.status === 413 ? '请求超过 1 MiB，请拆成多个批次。'
      : '请求失败，请检查网关连接和批量服务后重试。'), response.ok || isTransientBatchStatus(response.status))
  }
  return data as T
}

function loadModels() {
  return run(async () => {
    const result = await request<{ data: { id: string }[] }>('models')
    models.value = result.data.map(row => row.id)
    model.value = models.value[0] ?? ''
    if (!model.value) throw new Error('这个 Key 没有可用模型，请检查模型权限与渠道配置。')
  })
}

function loadHistory(before?: string) {
  return run(async () => {
    const page = await request<HistoryPage>(before ? 'batches?before=' + encodeURIComponent(before) : 'batches')
    history.value = before ? [...(history.value ?? []), ...page.items] : page.items
    nextCursor.value = page.nextCursor
  })
}

function openBatch(id: string) {
  jobId.value = id
  return submit()
}

function schedulePoll(delay: number) {
  if (!controller.signal.aborted) timer = setTimeout(() => run(() => refresh(true)), delay)
}

function retryPoll(cause: unknown) {
  if (!controller.signal.aborted && (awaitingFirstRead.value || active.value || pending.value)
      && cause instanceof BatchRequestError && cause.retryable) {
    retrying.value = true
    schedulePoll(batchRetryDelay(++pollFailures))
    return true
  }
  retrying.value = false
  return false
}

async function refresh(poll = false) {
  clearTimeout(timer)
  const cached = poll ? job.value : null
  const query = cached ? '?knownSucceeded=' + cached.succeeded : ''
  let next: Job
  try {
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(10_000)])
    next = await request<Job>('batches/' + jobId.value + query, undefined, undefined, signal)
  } catch (cause) {
    if (retryPoll(cause) && poll) return
    awaitingFirstRead.value = false
    throw cause
  }
  awaitingFirstRead.value = false
  retrying.value = false
  pollFailures = 0
  job.value = mergePolledResults(cached, next)
  if (!pending.value) confirmCancel.value = false
  if (active.value || pending.value) schedulePoll(BATCH_POLL_INTERVAL)
}

function submit() {
  return run(async () => {
    if (!lookup.value) {
      const requests = lines.value.map(content => ({ model: model.value, messages: [{ role: 'user', content }] }))
      let result: { id: string }
      try {
        const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(30_000)])
        result = await request<{ id: string }>('batches', { requests }, idem, signal)
      } catch (cause) {
        // 服务器可能已落库。用户主动重试相同内容时必须沿用同一幂等键。
        if (!(cause instanceof BatchRequestError && cause.retryable)) throw cause
        missingReceipt.value = true
        return
      }
      jobId.value = result.id
      draft.value = { id: result.id, model: model.value, questions: [...lines.value] }
      emit('remember', result.id)
      lookup.value = true
      newSubmission()
      // 拿到批次 ID 后只重试读取，首个快照到达前没有可用的进度计数。
      awaitingFirstRead.value = true
      return refresh(true)
    }
    await refresh()
    emit('remember', jobId.value)
  })
}

function cancel() {
  return run(async () => {
    clearTimeout(timer)
    try {
      await request('batches/' + jobId.value + '/cancel', {})
    } catch (cause) {
      retryPoll(cause)
      throw cause
    }
    confirmCancel.value = false
    await refresh()
  })
}

function reset(search: boolean) {
  clearTimeout(timer)
  retrying.value = false
  pollFailures = 0
  awaitingFirstRead.value = false
  job.value = null
  filter.value = 'all'
  if (!search) prompts.value = ''
  lookup.value = search
  history.value = null; nextCursor.value = null
  if (search) jobId.value = props.lastId
  confirmCancel.value = false
  error.value = ''; notice.value = ''
}

function prepareRetry() {
  if (!draft.value || !retryLines.value.length) return
  const questions = retryLines.value.join('\n')
  reset(false)
  model.value = draft.value.model
  prompts.value = questions
  newSubmission()
  notice.value = '已填入未扣款的失败项。请核对内容，提交后会创建新批次并重新计费。'
}

async function copyId() {
  try { await navigator.clipboard.writeText(jobId.value); notice.value = '已复制批次 ID。' }
  catch { error.value = '请选中批次 ID 手动复制。' }
}

function download(format: 'json' | 'csv') {
  if (!job.value) return
  const content = format === 'csv' ? resultsCsv(job.value) : JSON.stringify(job.value, null, 2)
  const type = format === 'csv' ? 'text/csv;charset=utf-8' : 'application/json'
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([content], { type }))
  link.download = 'batch-' + jobId.value + '.' + format
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}
</script>

<template>
  <header class="page-head">
    <div>
      <h1>批量任务</h1>
      <p v-if="job">结果按提交顺序排列，导出包含当前批次的全部条目。</p>
      <p v-else-if="lookup">使用提交账号下的有效 Key 查询批次。</p>
      <p v-else>一行一个问题，网关会逐条调用模型并单独计费。</p>
    </div>
    <div class="form-actions">
      <button v-if="job || awaitingFirstRead" class="secondary" :disabled="busy" @click="reset(true)">查询批次</button>
      <button class="secondary" :disabled="busy" @click="reset(job ? false : !lookup)">{{ job || lookup ? '新建批次' : '查询批次' }}</button>
    </div>
  </header>

  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
  <p v-if="notice" class="feedback success" role="status">{{ notice }}</p>
  <p v-if="retrying && job" class="muted" role="status">连接暂时中断，正在重试。已显示的结果已保留。</p>
  <p v-if="missingReceipt && !lookup" class="feedback error" role="alert">
    未收到提交回执。直接重试会沿用同一提交标识，网关只创建一次。更换 Key、修改问题或模型前，请先查询批次历史。
  </p>

  <section v-if="awaitingFirstRead" class="panel editor batch-result">
    <h2>批次已提交</h2>
    <div class="row-actions"><code>{{ jobId }}</code><button class="text-button" @click="copyId">复制批次 ID</button></div>
    <p class="muted" role="status">{{ retrying ? '连接暂时中断，正在重新查询进度，无需再次提交。' : '正在读取进度…' }}</p>
    <div v-if="retrying" class="form-actions">
      <button class="secondary" :disabled="busy" @click="run(() => refresh(true))">立即查询</button>
    </div>
  </section>

  <form v-else-if="!job" class="panel editor batch-form" @submit.prevent="submit">
    <div class="fields">
      <div class="field">
        <label>网关 Key
          <input v-model.trim="key" type="password" autocomplete="off" placeholder="sk-…" pattern="sk-.+" :disabled="busy" required>
        </label>
        <div class="field-hint">离开页面后清除。<button class="text-button" type="button" @click="emit('openKeys')">前往 API Keys</button></div>
      </div>
      <label v-if="lookup">批次 ID
        <input v-model.trim="jobId" class="mono" pattern="[a-f0-9]{32}" required placeholder="32 位批次 ID" :disabled="busy">
      </label>
      <div v-else class="field">
        <label for="batch-model">调用模型</label>
        <div class="model-row">
          <select id="batch-model" v-model="model" :disabled="busy || !models.length" required>
            <option value="" disabled>读取 Key 可用的模型</option>
            <option v-for="id in models" :key="id" :value="id">{{ id }}</option>
          </select>
          <button type="button" class="secondary" :disabled="busy || !key.startsWith('sk-')" @click="loadModels">读取模型</button>
        </div>
      </div>
    </div>
    <div v-if="!lookup" class="field">
      <div class="between">
        <label for="questions">问题列表</label>
        <span class="field-hint" :class="{ over: lines.length > 100 }">{{ lines.length }} / 100 条</span>
      </div>
      <textarea id="questions" v-model="prompts" rows="8" :disabled="busy" required
                :placeholder="'例如，解释什么是模型网关。\n再换一行，写下第二个问题。'"></textarea>
      <small class="field-hint">{{ lines.length > 100 ? '超过 100 条，请拆分后提交。' : '自动跳过空行。问题和结果会保存在网关数据库中，请勿输入密钥。' }}</small>
    </div>
    <div class="form-actions">
      <button class="primary" :disabled="busy || !key || (!lookup && (!model || !lines.length || lines.length > 100))">
        {{ busy ? '处理中…' : lookup ? '查询结果' : lines.length ? (missingReceipt ? '重试提交 ' : '提交 ') + lines.length + ' 条请求' : '提交批次' }}
      </button>
      <button v-if="lookup" type="button" class="secondary" :disabled="busy || !key.startsWith('sk-')" @click="loadHistory()">
        {{ history ? '刷新历史' : '查看历史' }}
      </button>
    </div>
  </form>

  <section v-else class="panel batch-result">
    <div class="editor">
      <div class="between">
        <div class="form-actions">
          <h2>{{ states[job.status] }}</h2>
          <span class="muted" aria-live="polite">已处理 {{ done }} / {{ job.total }} 条</span>
        </div>
        <div class="form-actions">
          <button v-if="pending && !confirmCancel" class="secondary" :disabled="busy" @click="confirmCancel = true">取消待处理项</button>
          <button class="secondary" :disabled="busy" @click="run(refresh)">刷新</button>
          <button class="secondary" @click="download('csv')">导出 CSV</button>
          <button class="primary" @click="download('json')">导出 JSON</button>
        </div>
      </div>
      <progress aria-label="批次进度" :max="job.total" :value="done"></progress>
      <div class="between">
        <span class="totals">成功 {{ job.succeeded }}　失败 {{ job.failed }}　执行中 {{ active }}　等待 {{ pending }}　已取消 {{ done - job.succeeded - job.failed }}</span>
        <div class="row-actions"><code>{{ job.id }}</code><button class="text-button" @click="copyId">复制批次 ID</button></div>
      </div>
      <div v-if="confirmCancel" class="form-actions">
        <span>确认取消 {{ pending }} 条等待中的请求？已开始的请求仍会计费。</span>
        <button class="danger" :disabled="busy" @click="cancel">确认取消</button>
        <button class="secondary" @click="confirmCancel = false">继续执行</button>
      </div>
    </div>
    <div class="between result-tools">
      <div class="amounts">
        <span>累计实扣 <strong>{{ cents(job.costMicro) }}</strong></span>
        <span>当前冻结 <strong>{{ cents(job.frozenMicro) }}</strong></span>
      </div>
      <div class="row-actions">
        <button v-if="retryLines.length" class="secondary" :disabled="busy" @click="prepareRetry">
          用 {{ retryLines.length }} 条失败项新建草稿
        </button>
        <label class="result-filter">筛选
          <select v-model="filter" aria-label="按状态筛选">
            <option value="all">全部（{{ job.total }}）</option>
            <option value="SUCCEEDED">成功（{{ job.succeeded }}）</option>
            <option value="FAILED">失败（{{ job.failed }}）</option>
            <option value="open">处理中（{{ active + pending }}）</option>
            <option value="CANCELLED">已取消（{{ done - job.succeeded - job.failed }}）</option>
          </select>
        </label>
      </div>
    </div>
    <p v-if="!rows.length" class="empty-result muted" role="status">
      没有符合条件的请求。<button class="text-button" @click="filter = 'all'">显示全部</button>
    </p>
    <ol v-else>
      <li v-for="{ item, sequence, question } in rows" :key="item.requestId">
        <div class="between">
          <div class="row-actions">
            <strong>第 {{ sequence }} 条</strong>
            <span class="status-pill" :class="item.status === 'SUCCEEDED' ? 'healthy' : item.status === 'FAILED' ? 'attention' : 'inactive'">{{ states[item.status] }}</span>
            <span class="muted">尝试 {{ item.attempts }} 次</span>
          </div>
          <div class="row-actions item-money">
            <span v-if="item.billingStatus === 'SETTLED'">实扣 {{ cents(item.costMicro) }}</span>
            <span v-else-if="item.billingStatus === 'RESERVED'">冻结 {{ cents(item.frozenMicro) }}</span>
            <span v-else-if="item.billingStatus === 'RELEASED'">已退款</span>
            <span v-else>尚无账单</span>
            <button v-if="item.billingStatus !== 'NONE'" class="text-button" @click="emit('openLedger', item.requestId)">查看流水</button>
          </div>
        </div>
        <p v-if="question" class="question">{{ question }}</p>
        <p v-if="item.result">{{ answerText(item) }}</p>
        <p v-else-if="item.error && item.status === 'FAILED'" class="over">{{ errors[item.error] ?? item.error }}</p>
      </li>
    </ol>
  </section>

  <section v-if="lookup && !job && history" class="panel history" aria-labelledby="batch-history-title">
    <div class="section-head"><h2 id="batch-history-title">批次历史</h2><span class="muted">按提交时间倒序 · UTC</span></div>
    <p v-if="!history.length" class="empty-result muted">当前账号还没有批次。</p>
    <ol v-else>
      <li v-for="batch in history" :key="batch.id">
        <div class="between">
          <div class="row-actions">
            <span>{{ states[batch.status] ?? batch.status }}</span>
            <span class="totals">{{ batch.createdAt.replace('T', ' ') }} · 共 {{ batch.total }} 条 · 成功 {{ batch.succeeded }} · 失败 {{ batch.failed }}</span>
            <code>{{ batch.id }}</code>
          </div>
          <button type="button" class="secondary" :disabled="busy" @click="openBatch(batch.id)">查看结果</button>
        </div>
      </li>
    </ol>
    <button v-if="nextCursor" type="button" class="secondary more-history" :disabled="busy" @click="loadHistory(nextCursor)">加载更多</button>
  </section>
</template>

<style scoped>
.batch-form, .batch-result, .history { box-shadow: none; }
.result-tools { border-block-start: 1px solid var(--line); background: #fbfcfe; padding: 12px 22px; }
.amounts, .result-filter { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.amounts, .item-money { font-size: var(--text-sm); color: var(--muted); font-variant-numeric: tabular-nums; }
.amounts strong { color: var(--text); font-size: 1rem; margin-left: 4px; }
.result-filter select { width: auto; font-size: var(--text-sm); }
.empty-result { padding: 20px 22px; }
.more-history { margin: 0 22px 20px; }
.question { font-weight: 620; }
.history .row-actions { min-width: 0; }
.history .section-head { flex-wrap: wrap; font-size: var(--text-sm); }
.batch-result p, textarea, code { overflow-wrap: anywhere; }
.between, .model-row { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.model-row select { flex: 1 1 12rem; min-width: 0; }
.batch-form textarea { line-height: 1.8; font-weight: 400; }
.batch-form button:disabled { cursor: not-allowed; }
.batch-form .text-button, .batch-result .text-button { min-height: 28px; padding: 0 4px; }
.over { color: var(--crimson); }
progress { width: 100%; height: 9px; border: 0; background: var(--tint); border-radius: 5px; overflow: hidden; accent-color: var(--accent); }
progress::-webkit-progress-bar { background: var(--tint); }
progress::-webkit-progress-value { background: var(--accent); }
.totals, code { font-size: var(--text-sm); font-variant-numeric: tabular-nums; color: var(--muted); overflow-wrap: anywhere; }
code { font-family: var(--font-mono); }
ol { list-style: none; padding: 0; margin: 0; }
li { border-top: 1px solid var(--line); padding: 16px 22px; }
li p { white-space: pre-wrap; overflow-wrap: anywhere; margin-top: 8px; line-height: 1.7; }
@media (max-width: 600px) {
  .batch-result .editor, .batch-form, .result-tools, li { padding: 16px; }
  .batch-form .field, .batch-form .fields { min-width: 0; }
}
</style>
