<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { api, useTask, type Channel } from './api'

const rows = ref<Channel[]>([]), edit = ref<Channel | null>(null), show = ref(false)
const form = reactive({ name: '', type: 'mock', baseUrl: '', apiKey: '', priority: 0, weight: 1, abilities: '' })
const { busy, error, notice, run } = useTask()
async function refresh() { rows.value = await api<Channel[]>('/api/admin/channels') }
onMounted(() => run(refresh))
function editor(channel: Channel | null) {
  edit.value = channel
  Object.assign(form, { name: channel?.name ?? '', type: channel?.type ?? 'mock', baseUrl: channel?.baseUrl ?? '',
    apiKey: '', priority: channel?.priority ?? 0, weight: channel?.weight ?? 1,
    abilities: channel?.abilities.map(a => [a.groupName, a.model, a.enabled].join(',')).join('\n') ?? '' })
  show.value = true
}
function save() {
  return run(async () => {
    const abilities = form.abilities.split('\n').map(line => line.trim()).filter(Boolean).map(line => {
      const [groupName, model, enabled = '1', ...extra] = line.split(',').map(part => part.trim())
      if (!groupName || !model || extra.length || !['0', '1'].includes(enabled)) {
        throw new Error('能力列表每行请填写“分组,模型”或“分组,模型,开关”。')
      }
      return { groupName, model, enabled: Number(enabled) }
    })
    await api('/api/admin/channels', edit.value ? 'PATCH' : 'POST', {
      id: edit.value?.id, name: form.name, type: form.type, baseUrl: form.baseUrl,
      apiKey: form.apiKey || undefined, priority: form.priority, weight: form.weight, abilities
    })
    show.value = false
    form.apiKey = ''
    await refresh()
    notice.value = '渠道与路由能力已保存。'
  })
}
function toggle(channel: Channel) {
  return run(async () => {
    const status = channel.status === 1 ? 2 : 1
    await api('/api/admin/channels', 'PATCH', { id: channel.id, status })
    await refresh()
    notice.value = status === 1 ? '渠道已启用。' : '渠道已停用。'
  })
}
function probe(channel: Channel) {
  return run(async () => {
    const result = await api<{ reachable: boolean; upstreamStatus: number | null; latencyMs: number }>(`/api/admin/channels/${channel.id}/test`, 'POST')
    if (!result.reachable) throw new Error(`「${channel.name}」连接测试失败（上游 ${result.upstreamStatus ?? '无响应'}）。`)
    notice.value = `「${channel.name}」连接成功 · ${result.latencyMs} ms`
  })
}
const state: Record<string, string> = { CLOSED: '正常', OPEN: '熔断中', HALF_OPEN: '试探中' }
</script>
<template>
  <header class="page-head"><div><h1>上游渠道</h1><p>配置模型路由、权重和启用状态，排查上游连通性。</p></div>
    <button v-if="!show" class="primary" @click="editor(null)">新建渠道</button></header>
  <p v-if="error" class="feedback error" role="alert">{{ error }}</p><p v-if="notice" class="feedback success" role="status">{{ notice }}</p>
  <form v-if="show" class="panel editor" @submit.prevent="save">
    <h2>{{ edit ? '编辑渠道' : '新建渠道' }}</h2>
    <div class="fields">
      <label>渠道名称<input v-model="form.name" required maxlength="64"></label>
      <label>提供方<select v-model="form.type"><option value="mock">Mock</option><option value="openai">OpenAI</option><option value="deepseek">DeepSeek</option></select></label>
      <label>上游 Base URL<input v-model="form.baseUrl" type="url" required maxlength="255" placeholder="http://mock-upstream:8081/v1"></label>
      <label>上游 API Key<input v-model="form.apiKey" type="password" autocomplete="new-password" :required="!edit" :placeholder="edit ? '留空保留现有凭据' : '提交后加密保存'"></label>
      <label>优先级<input v-model.number="form.priority" type="number" min="-2147483648" max="2147483647" required></label>
      <label>权重<input v-model.number="form.weight" type="number" min="0" max="2147483647" required></label>
      <label class="wide">模型能力<textarea v-model="form.abilities" required rows="3" placeholder="default,mock-fast,1"></textarea><small>每行一项，依次填分组、模型、开关。开关省略时默认启用。</small></label>
    </div>
    <div class="form-actions"><button class="primary" :disabled="busy">{{ busy ? '保存中…' : '保存渠道' }}</button><button type="button" class="secondary" @click="show = false; form.apiKey = ''">取消</button></div>
  </form>
  <section class="panel">
    <div class="section-head"><h2>渠道列表</h2><button class="secondary" :disabled="busy" @click="run(refresh)">刷新状态</button></div>
    <div class="table-wrap" tabindex="0">
      <table><thead><tr><th>渠道</th><th>模型能力</th><th>优先级 / 权重</th><th>状态</th><th>操作</th></tr></thead>
        <tbody><tr v-for="row in rows" :key="row.id">
          <td><strong>{{ row.name }}</strong><small class="mono">{{ row.baseUrl }}</small></td>
          <td><span v-for="a in row.abilities" :key="a.groupName + a.model" class="ability">{{ a.groupName }} / {{ a.model }}{{ a.enabled ? '' : '（停用）' }}</span></td>
          <td>{{ row.priority }} / {{ row.weight }}</td>
          <td><span class="tag" :class="row.status !== 1 ? 'inactive' : row.circuitState === 'CLOSED' ? 'healthy' : 'attention'">{{ row.status !== 1 ? '已停用' : state[row.circuitState] }}</span></td>
          <td><div class="row-actions"><button class="text-button" :disabled="busy" @click="probe(row)">连接测试</button><button class="text-button" @click="editor(row)">编辑</button><button class="text-button" :disabled="busy" @click="toggle(row)">{{ row.status === 1 ? '停用' : '启用' }}</button></div></td>
        </tr></tbody>
      </table>
      <p v-if="!rows.length" class="empty">{{ busy ? '正在读取渠道…' : '还没有渠道。先新建一个渠道，再为可用模型设置价格。' }}</p>
    </div>
  </section>
</template>
