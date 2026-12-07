<script setup lang="ts">
import { ref } from 'vue'
import { api, day, cents, signedCents, time, useTask, type Money } from './api'

interface Diff { id: number; accountId: number; kind: string; expected: Money; actual: Money; status: number; createdAt: string }
interface DiffResponse { date: string; diffs: Diff[] }

const date = ref(day()), rows = ref<Diff[]>([]), queried = ref(false)
const { busy, error, run } = useTask()

const kind: Record<string, string> = {
  AVAILABLE_MISMATCH: '可用额度不符',
  FROZEN_MISMATCH: '冻结额度不符',
  STALE_PENDING: '预扣超时未决',
  DEPT_SETTLE_MISMATCH: '部门跨级结算不符'
}

function diffGap(expected: Money, actual: Money) {
  try {
    return signedCents((BigInt(actual) - BigInt(expected)).toString())
  } catch {
    return '-'
  }
}

function load() {
  return run(async () => {
    const response = await api<DiffResponse | Diff[]>('/api/admin/reconcile/diffs?date=' + date.value)
    rows.value = Array.isArray(response) ? response : (response.diffs ?? [])
    queried.value = true
  })
}
</script>

<template>
  <header class="page-head">
    <div>
      <h1>对账差异</h1>
      <p>检索每日凌晨只读快照对账记录，核查账户余额、冻结账单与部门跨级结算一致性。</p>
    </div>
  </header>

  <form class="toolbar" @submit.prevent="load">
    <div class="field">
      <label>业务日期（UTC）<input type="date" v-model="date" required></label>
    </div>
    <button class="primary" :disabled="busy">{{ busy ? '查询中…' : '查询差异' }}</button>
    <span class="muted">对账任务只报告差异，不自动改写账户余额</span>
  </form>

  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>

  <section class="panel">
    <div class="section-head">
      <h2>差异记录</h2>
      <span v-if="queried" class="muted">{{ date }} 共检出 {{ rows.length }} 条差异</span>
    </div>
    <div class="table-wrap" tabindex="0">
      <table>
        <thead>
          <tr>
            <th>账户 ID</th>
            <th>差异类型</th>
            <th>应有金额</th>
            <th>实际金额</th>
            <th>偏差（实际 − 应有）</th>
            <th>处理状态</th>
            <th>发现时间（UTC）</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.id">
            <td><strong>{{ row.accountId }}</strong></td>
            <td>{{ kind[row.kind] ?? row.kind }}</td>
            <td>{{ cents(row.expected) }}</td>
            <td>{{ cents(row.actual) }}</td>
            <td class="delta-warn">{{ diffGap(row.expected, row.actual) }}</td>
            <td>
              <span class="status-pill" :class="row.status === 0 ? 'attention' : 'healthy'">
                {{ row.status === 0 ? '待处理' : '已处理' }}
              </span>
            </td>
            <td>{{ time(row.createdAt) }}</td>
          </tr>
        </tbody>
      </table>
      <p v-if="!rows.length" class="empty">{{ queried ? '所选日期没有已记录的差异。' : '请选择业务日期并点击“查询差异”。' }}</p>
    </div>
  </section>
</template>
