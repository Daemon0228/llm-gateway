<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { api, cents, list, previewMicro, time, useTask, type Key } from './api'

defineProps<{ batchEnabled: boolean }>()
const emit = defineEmits<{ openBatch: [key: string] }>()
const keys = ref<Key[]>([]), show = ref(false), secret = ref(''), editing = ref<Key | null>(null)
const disable = ref<Key | null>(null)
const form = reactive({ name: '', models: '', quota: '', rpm: 60, tpm: 100000, expiry: '' })
const { busy, error, notice, run } = useTask()

async function refresh() { keys.value = await api<Key[]>('/api/tokens') }
onMounted(() => run(refresh))

function editor(key: Key | null) {
  editing.value = key
  Object.assign(form, {
    name: key?.name ?? '',
    models: key?.models ?? '',
    quota: '',
    rpm: key?.rpmLimit ?? 60,
    tpm: key?.tpmLimit ?? 100000,
    expiry: key?.expiresAt?.slice(0, 16) ?? ''
  })
  show.value = true
}

function save() {
  return run(async () => {
    const body = {
      name: form.name.trim(),
      models: list(form.models),
      rpmLimit: form.rpm,
      tpmLimit: form.tpm,
      expiresAt: form.expiry || null
    }
    const rawQuota = form.quota.trim()
    if (editing.value) {
      await api('/api/tokens', 'PATCH', {
        ...body,
        id: editing.value.id,
        clearExpiry: !form.expiry,
        quotaDelta: rawQuota && rawQuota !== '0' ? rawQuota : null,
        quotaVersion: editing.value.version
      })
      notice.value = 'Key 设置已保存。'
    } else {
      const created = await api<{ key: string; token: Key }>('/api/tokens', 'POST', {
        ...body,
        quota: rawQuota || null
      })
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
  try {
    await navigator.clipboard.writeText(secret.value)
    notice.value = '已复制 Key 到剪贴板。'
  } catch {
    error.value = '无法访问剪贴板，请手动选中并复制。'
  }
}
</script>

<template>
  <header class="page-head">
    <div>
      <h1>API Keys</h1>
      <p>签发与管理网关调用凭据，按 Key 独立设定可用模型、滑动窗口限流与预算上限。</p>
    </div>
    <button v-if="!show" class="primary" @click="editor(null)">创建 Key</button>
  </header>

  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
  <p v-if="notice" class="feedback success" role="status">{{ notice }}</p>

  <section v-if="secret" class="panel secret-box">
    <div>
      <h2>妥善保存新签发的 Key</h2>
      <p>网关仅存储 SHA-256 哈希，明文密钥只展示这一次，请立即复制保存。</p>
    </div>
    <div class="form-actions">
      <input :value="secret" aria-label="新 Key 明文" readonly spellcheck="false" class="mono">
      <button class="primary" @click="copy">复制密钥</button>
      <button v-if="batchEnabled" class="secondary" @click="emit('openBatch', secret)">用此 Key 新建批次</button>
      <button class="secondary" @click="secret = ''">已保存，关闭</button>
    </div>
  </section>

  <form v-if="show" class="panel editor" @submit.prevent="save">
    <div>
      <h2>{{ editing ? '编辑 Key 配置' : '创建新 Key' }}</h2>
      <p class="muted">RPM 或 TPM 设为 0 表示不限制对应维度；1 元等于 1,000,000 微元。</p>
    </div>
    <div class="fields">
      <div class="field">
        <label>名称<input v-model="form.name" required maxlength="64" placeholder="例如：研发助手生产环境"></label>
      </div>
      <div class="field">
        <label>可用模型<input v-model="form.models" placeholder="逗号分隔，留空允许全部模型"></label>
      </div>
      <div class="field">
        <label>每分钟请求数<input v-model.number="form.rpm" type="number" min="0" max="2147483647" required></label>
      </div>
      <div class="field">
        <label>每分钟 Token 数<input v-model.number="form.tpm" type="number" min="0" max="2147483647" required></label>
      </div>
      <div class="field">
        <label>到期时间（UTC）<input v-model="form.expiry" type="datetime-local"></label>
      </div>
      <div v-if="!editing || editing.accountId" class="field">
        <label>{{ editing ? '额度增减（微元）' : '初始 Key 额度（微元）' }}<input v-model="form.quota" inputmode="numeric" :pattern="editing ? '-?[0-9]+' : '[0-9]+'" :placeholder="editing ? '留空不调整额度' : '留空不单设 Key 限额'"></label>
        <span v-if="previewMicro(form.quota)" class="field-hint live-amount">{{ previewMicro(form.quota) }}</span>
      </div>
    </div>
    <div class="form-actions">
      <button class="primary" :disabled="busy">{{ busy ? '保存中…' : '保存 Key' }}</button>
      <button class="secondary" type="button" @click="show = false">取消</button>
    </div>
  </form>

  <section v-if="disable" class="feedback warning form-actions" aria-label="确认禁用 Key">
    <span>禁用「{{ disable.name }}」后，网关会主动清除鉴权缓存。缓存清除失败时，其他实例可能在 5 秒内仍接受该 Key。</span>
    <button class="danger" :disabled="busy" @click="setStatus(disable, 0)">确认禁用</button>
    <button class="secondary" @click="disable = null">取消</button>
  </section>

  <section class="panel">
    <div class="section-head">
      <div>
        <h2>我的 Key 列表</h2>
        <p>共 {{ keys.length }} 个凭据，所有调用同时受所属部门与个人预算约束。</p>
      </div>
      <button class="secondary" :disabled="busy" @click="run(refresh)">刷新</button>
    </div>
    <div class="table-wrap" tabindex="0">
      <table>
        <thead>
          <tr>
            <th>名称与前缀</th>
            <th>状态</th>
            <th>Key 剩余额度</th>
            <th>模型范围</th>
            <th>RPM / TPM 限额</th>
            <th>到期时间（UTC）</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="key in keys" :key="key.id">
            <td>
              <strong>{{ key.name }}</strong>
              <small class="mono">{{ key.keyPrefix }}…</small>
            </td>
            <td>
              <span class="status-pill" :class="key.status ? 'healthy' : 'inactive'">{{ key.status ? '已启用' : '已禁用' }}</span>
            </td>
            <td>
              <strong>{{ key.accountId ? cents(key.quota) : '共享上级预算' }}</strong>
              <small v-if="key.accountId">已用 {{ cents(key.usedQuota ?? 0) }}</small>
            </td>
            <td>{{ key.models || '全部模型' }}</td>
            <td>{{ key.rpmLimit.toLocaleString() }} / {{ key.tpmLimit.toLocaleString() }}</td>
            <td>{{ time(key.expiresAt) }}</td>
            <td>
              <div class="row-actions">
                <button class="text-button" @click="editor(key)">编辑</button>
                <button v-if="key.status" class="text-button remove" @click="disable = key">禁用</button>
                <button v-else class="text-button" @click="setStatus(key, 1)">启用</button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
      <p v-if="!keys.length" class="empty">{{ busy ? '正在读取 Key…' : '尚未创建任何 Key。新建后可直接用于 OpenAI SDK 或 Coding Agent Harness。' }}</p>
    </div>
  </section>
</template>
