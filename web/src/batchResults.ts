export interface BatchItem {
  requestId: string
  status: string
  attempts: number
  error: string | null
  billingStatus: 'NONE' | 'RESERVED' | 'SETTLED' | 'RELEASED'
  costMicro: string | null
  frozenMicro: string | null
  result: { choices?: { message?: { content?: string } }[] } | null
}

export interface BatchSummary {
  id: string
  status: string
  total: number
  succeeded: number
  failed: number
  createdAt: string
}

export interface BatchJob extends Omit<BatchSummary, 'createdAt'> {
  items: BatchItem[]
  costMicro: string
  frozenMicro: string
}

export type Draft = { id: string; model: string; questions: string[] }

export function answers(job: BatchJob, draft: Draft | null) {
  const matches = draft?.id === job.id && draft.questions.length === job.items.length
  return job.items.map((item, index) => ({
    item, sequence: index + 1, question: matches ? draft.questions[index] : undefined,
  }))
}

export function failedQuestions(job: BatchJob, draft: Draft | null) {
  if (job.items.some(i => i.status === 'RUNNING' || i.status === 'PENDING')) return []
  return answers(job, draft).flatMap(({ item, question }) =>
    item.status === 'FAILED' && (item.billingStatus === 'NONE' || item.billingStatus === 'RELEASED')
      && question ? [question] : [])
}

export function answerText(item: BatchItem) {
  return item.result?.choices?.[0]?.message?.content ?? (item.result ? JSON.stringify(item.result) : '')
}

// 模型返回的文本可能被表格程序当作公式。仍按 CSV 规则处理引号、逗号和换行。
function cell(value: unknown) {
  const raw = String(value ?? '')
  const text = /^[\s\u0000-\u001f]*[=+\-@＝＋－＠]/u.test(raw) || /^[\t\r\n]/.test(raw) ? "'" + raw : raw
  return '"' + text.replaceAll('"', '""') + '"'
}

export function resultsCsv(job: BatchJob) {
  const header = ['序号', '请求 ID', '状态', '尝试次数', '账务状态', '实扣（微元）', '冻结（微元）', '错误码', '模型回复']
  const rows = job.items.map((item, index) => [
    index + 1, item.requestId, item.status, item.attempts, item.billingStatus,
    item.costMicro, item.frozenMicro, item.error, answerText(item),
  ])
  return '\uFEFF' + [header, ...rows].map(row => row.map(cell).join(',')).join('\r\n') + '\r\n'
}

export function mergePolledResults(cached: BatchJob | null, next: BatchJob) {
  if (!cached || next.id !== cached.id || next.succeeded !== cached.succeeded) return next
  const results = new Map(cached.items.map(item => [item.requestId, item.result]))
  return {
    ...next,
    items: next.items.map(item => ({
      ...item,
      result: item.status === 'SUCCEEDED' ? item.result ?? results.get(item.requestId) ?? null : null,
    })),
  }
}
