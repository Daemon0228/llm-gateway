import { shallowRef, ref } from 'vue'

export type Money = string | number
export interface Account { accountId: number; quota: Money; frozenQuota: Money; usedQuota: Money; version: number }
export interface User { id: number; username: string; role: number; deptId: number }
export interface Session { token: string; expiresIn: number; user: User }
export const session = shallowRef<Session | null>(null)
export interface Page<T> { items: T[]; nextCursor: string | null }
export interface Usage { day: string; model: string; promptTokens: number; completionTokens: number; cachedTokens: number; calls: number; cost: Money }
export interface Call { id: number; requestId: string; traceId: string | null; model: string; createdAt: string; statusCode: number; channelId: number | null; cost: Money; promptTokens: number; completionTokens: number; latencyMs: number; retryCount: number; errorType: string | null }
export interface Attempt { attemptId: string; requestId: string; traceId: string | null; attemptNo: number; channelId: number; model: string; protocol: string; isStream: boolean; status: string; httpStatus: number | null; errorType: string | null; upstreamRequestId: string | null; promptTokens: number; completionTokens: number; cachedTokens: number; estimatedCost: Money; ttftMs: number | null; latencyMs: number | null; startedAt: string; finishedAt: string | null }
export interface Ledger { id: number; accountId: number; ownerType: number; requestId: string | null; type: string; deltaAvailable: Money; deltaFrozen: Money; balanceAfter: Money; operator: string | null; createdAt: string }
export interface Key extends Partial<Account> { id: number; name: string; keyPrefix: string; rpmLimit: number; tpmLimit: number; models: string | null; status: number; expiresAt: string | null }
export interface Ability { groupName: string; model: string; enabled: number }
export interface Channel { id: number; name: string; type: string; baseUrl: string; priority: number; weight: number; status: number; circuitState: string; ewmaLatencyMs: number | null; ewmaErrorRate: number | null; healthSamples: number; abilities: Ability[] }
export interface Price { model: string; inputPrice: Money; outputPrice: Money; cachedInputPrice: Money | null; updatedAt: string }

export async function api<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const actor = session.value
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  if (actor) headers.Authorization = 'Bearer ' + actor.token
  const response = await fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) })
  const payload = await response.json().catch(() => null)
  if (response.ok) return payload as T
  if (response.status === 401 && actor === session.value && actor) session.value = null
  const translations: Record<string, string> = {
    invalid_credentials: '账号或密码错误，请检查后重试。',
    unauthorized: '登录已失效，请重新登录。',
    invalid_token: '登录已失效，请重新登录。',
    forbidden: '当前账号没有执行此操作的权限。',
    quota_version_conflict: '额度已被他人修改，请刷新版本号后重试。',
    department_already_exists: '该部门名称已存在，请换用其他名称。',
    database_unavailable: '数据库暂不可用，请稍后重试。',
    jwt_unavailable: '网关尚未配置管理登录密钥。',
  }
  throw new Error(translations[payload?.error?.code] ?? payload?.error?.message ?? `请求失败（HTTP ${response.status}）`)
}

export function useTask() {
  const busy = ref(false), error = ref(''), notice = ref('')
  async function run(action: () => Promise<void>) {
    if (busy.value) return
    busy.value = true
    error.value = ''
    notice.value = ''
    try { await action() }
    catch (cause) { error.value = cause instanceof Error ? cause.message : '操作失败，请重试。' }
    finally { busy.value = false }
  }
  return { busy, error, notice, run }
}

export function cents(value: Money | null | undefined) {
  if (value === null || value === undefined || value === '') return '-'
  try {
    const amount = BigInt(value), magnitude = amount < 0n ? -amount : amount
    const fraction = String(magnitude % 1000000n).padStart(6, '0').replace(/0+$/, '')
    return `${amount < 0n ? '−' : ''}¥${(magnitude / 1000000n).toLocaleString('zh-CN')}${fraction ? '.' + fraction.padEnd(2, '0') : '.00'}`
  } catch {
    return '-'
  }
}

export function signedCents(value: Money | null | undefined) {
  if (value === null || value === undefined || value === '') return '-'
  try {
    const amount = BigInt(value)
    if (amount > 0n) return '+' + cents(amount.toString())
    return cents(amount.toString())
  } catch {
    return '-'
  }
}

export function previewMicro(raw: string) {
  const trimmed = raw.trim()
  if (!trimmed || !/^-?\d+$/.test(trimmed)) return ''
  return `折合 ${cents(trimmed)}`
}

export function time(value: string | null | undefined) { return value ? value.replace('T', ' ').slice(0, 19) : '-' }
export function day() { return new Date().toISOString().slice(0, 10) }
export function list(value: string) { return value.split(/[,，\n]/).map(s => s.trim()).filter(Boolean) }
export function traceUrl(traceId: string) {
  const base = ((import.meta.env.VITE_GRAFANA_URL as string | undefined) || 'http://127.0.0.1:13000').replace(/\/+$/, '')
  const panes = JSON.stringify({
    t: {
      datasource: 'tempo',
      queries: [{ refId: 'A', datasource: { type: 'tempo', uid: 'tempo' }, queryType: 'traceql', query: traceId }],
    },
  })
  return `${base}/explore?schemaVersion=1&panes=${encodeURIComponent(panes)}`
}
