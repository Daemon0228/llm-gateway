<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api, cents, session, useTask, type Account } from './api'
defineProps<{ isAdmin: boolean }>()
const dept = reactive({ name: '', initial: '' })
const adjustment = reactive({ level: 'employee', id: '', version: '', delta: '' })
const created = ref<(Account & { id: number; name: string }) | null>(null), result = ref<Account | null>(null)
const { busy, notice, error, run } = useTask()
function create() {
  return run(async () => {
    created.value = await api('/api/admin/departments', 'POST', { name: dept.name, initialQuota: dept.initial || null })
    adjustment.id = String(created.value!.id)
    adjustment.version = String(created.value!.version)
    adjustment.level = 'department'
    notice.value = '部门已创建。'
  })
}
function adjust() {
  return run(async () => {
    const payload = { version: Number(adjustment.version), delta: adjustment.delta }
    result.value = adjustment.level === 'department'
      ? await api('/api/admin/departments', 'PATCH', { ...payload, id: adjustment.id })
      : await api(`/api/dept/users/${Number(adjustment.id)}/quota`, 'PATCH', payload)
    adjustment.version = String(result.value!.version)
    notice.value = '额度已调整并写入流水。'
  })
}
</script>
<template>
  <header class="page-head"><div><h1>部门预算</h1><p>为部门和员工账户设定预算。每次调整都会留下流水。</p></div></header>
  <p v-if="error" class="feedback error" role="alert">{{ error }}</p><p v-if="notice" class="feedback success" role="status">{{ notice }}</p>
  <form v-if="isAdmin" class="panel editor" @submit.prevent="create">
    <h2>新建部门</h2><div class="fields"><label>部门名称<input required v-model="dept.name" maxlength="64"></label>
      <label>初始预算（微元）<input v-model="dept.initial" pattern="[0-9]+" inputmode="numeric" placeholder="留空默认为 0"></label></div>
    <div class="form-actions"><button class="primary" :disabled="busy">创建部门</button></div>
    <p v-if="created" class="feedback success">部门 {{ created.name }} · ID {{ created.id }} · 可用 {{ cents(created.quota) }}</p>
  </form>
  <form class="panel editor" @submit.prevent="adjust">
    <h2>调整额度</h2><p class="muted">当前部门 ID {{ session?.user.deptId }}。正数增加额度，负数减少额度。</p>
    <div class="fields">
      <label v-if="isAdmin">账户层级<select v-model="adjustment.level"><option value="employee">员工</option><option value="department">部门</option></select></label>
      <label>{{ adjustment.level === 'department' ? '部门 ID' : '员工 ID' }}<input v-model="adjustment.id" required inputmode="numeric" pattern="[1-9][0-9]*"></label>
      <label>当前版本号<input v-model="adjustment.version" required inputmode="numeric" pattern="[0-9]+"></label>
      <label>额度增减（微元）<input v-model="adjustment.delta" required inputmode="numeric" pattern="-?[0-9]+"></label>
    </div>
    <div class="form-actions"><button class="primary" :disabled="busy">提交调整</button></div>
    <p v-if="result" class="feedback success">账户 {{ result.accountId }} · 可用 {{ cents(result.quota) }} · 版本 {{ result.version }}</p>
  </form>
</template>
