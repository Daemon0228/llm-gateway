<script setup lang="ts">
import { ref } from 'vue'
import { api, day, cents, time, useTask, type Money } from './api'
interface Diff { id: number; accountId: number; kind: string; expected: Money; actual: Money; status: number; createdAt: string }
const date = ref(day()), rows = ref<Diff[]>([]), queried = ref(false)
const { busy, error, run } = useTask()
const kind: Record<string, string> = { AVAILABLE_MISMATCH: '可用额度不符', FROZEN_MISMATCH: '冻结额度不符', STALE_PENDING: '预扣超时', DEPT_SETTLE_MISMATCH: '跨级结算不符' }
function load() { return run(async () => { rows.value = await api('/api/admin/reconcile/diffs?date=' + date.value); queried.value = true }) }
</script>
<template>
  <header class="page-head"><div><h1>对账差异</h1><p>查看每日对账发现的差异，定位需要人工核对的账户。</p></div></header>
  <form class="toolbar" @submit.prevent="load"><label>业务日期（UTC）<input type="date" v-model="date" required></label><button class="primary" :disabled="busy">{{ busy ? '查询中…' : '查询差异' }}</button></form>
  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
  <section class="panel"><div class="section-head"><h2>差异记录</h2></div><div class="table-wrap" tabindex="0">
    <table><thead><tr><th>账户 ID</th><th>差异类型</th><th>应有金额</th><th>实际金额</th><th>状态</th><th>发现时间（UTC）</th></tr></thead>
      <tbody><tr v-for="row in rows" :key="row.id"><td>{{ row.accountId }}</td><td>{{ kind[row.kind] ?? row.kind }}</td><td>{{ cents(row.expected) }}</td><td>{{ cents(row.actual) }}</td><td>{{ row.status === 0 ? '待处理' : '已处理' }}</td><td>{{ time(row.createdAt) }}</td></tr></tbody>
    </table><p v-if="!rows.length" class="empty">{{ queried ? '所选日期没有已记录的差异。' : '选择业务日期并查询。' }}</p>
  </div></section>
</template>
