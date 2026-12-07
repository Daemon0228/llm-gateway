<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { api, cents, list, time, useTask, type Key } from './api'

const keys = ref<Key[]>([]), show = ref(false), secret = ref(''), editing = ref<Key | null>(null)
const disable = ref<Key | null>(null)
const form = reactive({ name: '', models: '', quota: '', rpm: 60, tpm: 100000, expiry: '' })
const { busy, error, notice, run } = useTask()
async function refresh() { keys.value = await api<Key[]>('/api/tokens') }
onMounted(() => run(refresh))
function editor(key: Key | null) {
  editing.value = key
  Object.assign(form, { name: key?.name ?? '', models: key?.models ?? '', quota: '',
    rpm: key?.rpmLimit ?? 60, tpm: key?.tpmLimit ?? 100000, expiry: key?.expiresAt?.slice(0, 16) ?? '' })
  show.value = true
}
function save() {
  return run(async () => {
    const body = { name: form.name.trim(), models: list(form.models), rpmLimit: form.rpm, tpmLimit: form.tpm,
      expiresAt: form.expiry || null }
    if (editing.value) {
      await api('/api/tokens', 'PATCH', { ...body, id: editing.value.id, clearExpiry: !form.expiry,
        quotaDelta: form.quota || null, quotaVersion: editing.value.version })
      notice.value = 'Key 设置已保存。'
    } else {
      const created = await api<{ key: string; token: Key }>('/api/tokens', 'POST', { ...body, quota: form.quota || null })
      secret.value = created.key
      notice.value = 'Key 已创建。'
    }
    show.value = false
    await refresh()
  })
}
function setStatus(key: Key, status: number) {
  return run(async () => {
    await api('/api/tokens', 'PATCH', { id: key.id, status })
    disable.value = null
    notice.value = status ? 'Key 已启用。' : 'Key 已禁用。后续请求将被拒绝。'
    await refresh()
  })
}
async function copy() {
  try { await navigator.clipboard.writeText(secret.value); notice.value = '已复制 Key。' }
  catch { error.value = '无法访问剪贴板，可手动选中并复制。' }
}
</script>
<template>
  <header class="page-head"><div><h1>API Keys</h1><p>管理你的网关凭据、调用限制和额度。</p></div>
    <button v-if="!show" class="primary" @click="editor(null)">创建 Key</button></header>
  <p v-if="error" class="feedback error" role="alert">{{ error }}</p><p v-if="notice" class="feedback success" role="status">{{ notice }}</p>
  <section v-if="secret" class="panel secret-box">
    <h2>保存新 Key</h2><p>此密钥只显示这一次。请复制到安全位置再关闭。</p>
    <div class="form-actions"><input :value="secret" aria-label="新 Key 明文" readonly spellcheck="false" class="mono"><button class="primary" @click="copy">复制</button><button class="secondary" @click="secret = ''">已保存，关闭</button></div>
  </section>
  <form v-if="show" class="panel editor" @submit.prevent="save">
    <h2>{{ editing ? '编辑 Key' : '创建 Key' }}</h2>
    <div class="fields">
      <label>名称<input v-model="form.name" required maxlength="64"></label>
      <label>可用模型<input v-model="form.models" placeholder="逗号分隔，留空允许全部"></label>
      <label>每分钟请求数<input v-model.number="form.rpm" type="number" min="0" max="2147483647" required></label>
      <label>每分钟 Token 数<input v-model.number="form.tpm" type="number" min="0" max="2147483647" required></label>
      <label>到期时间（UTC）<input v-model="form.expiry" type="datetime-local"></label>
      <label v-if="!editing || editing.accountId">{{ editing ? '额度增减（微元）' : '初始 Key 额度（微元）' }}
        <input v-model="form.quota" inputmode="numeric" :pattern="editing ? '-?[0-9]+' : '[0-9]+'" :placeholder="editing ? '留空不调整' : '留空不单设 Key 额度'"></label>
    </div>
    <p class="muted">RPM 或 TPM 填 0 表示关闭对应限制。1 元等于 1,000,000 微元。</p>
    <div class="form-actions"><button class="primary" :disabled="busy">{{ busy ? '保存中…' : '保存 Key' }}</button><button class="secondary" type="button" @click="show = false">取消</button></div>
  </form>
  <section v-if="disable" class="feedback warning form-actions" aria-label="确认禁用 Key">
    <span>禁用「{{ disable.name }}」后，使用该 Key 的新请求会立即失败。</span>
    <button class="danger" :disabled="busy" @click="setStatus(disable, 0)">确认禁用</button>
    <button class="secondary" @click="disable = null">取消</button>
  </section>
  <section class="panel">
    <div class="section-head"><h2>我的 Key</h2><button class="secondary" :disabled="busy" @click="run(refresh)">刷新</button></div>
    <div class="table-wrap" tabindex="0">
      <table><thead><tr><th>名称与前缀</th><th>状态</th><th>可用额度</th><th>RPM / TPM</th><th>到期（UTC）</th><th>操作</th></tr></thead>
        <tbody><tr v-for="key in keys" :key="key.id">
          <td><strong>{{ key.name }}</strong><small class="mono">{{ key.keyPrefix }}…</small></td>
          <td><span class="tag" :class="key.status ? 'healthy' : 'inactive'">{{ key.status ? '已启用' : '已禁用' }}</span></td>
          <td>{{ key.accountId ? cents(key.quota) : '不单设' }}</td><td>{{ key.rpmLimit }} / {{ key.tpmLimit }}</td><td>{{ time(key.expiresAt) }}</td>
          <td><div class="row-actions"><button class="text-button" @click="editor(key)">编辑</button><button v-if="key.status" class="text-button remove" @click="disable = key">禁用</button><button v-else class="text-button" @click="setStatus(key, 1)">启用</button></div></td>
        </tr></tbody>
      </table>
      <p v-if="!keys.length" class="empty">{{ busy ? '正在读取 Key…' : '还没有 Key。创建后可用于 OpenAI SDK 或 Harness。' }}</p>
    </div>
  </section>
</template>
