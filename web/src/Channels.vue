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
  Object.assign(form, {
    name: channel?.name ?? '',
    type: channel?.type ?? 'mock',
    baseUrl: channel?.baseUrl ?? '',
    apiKey: '',
    priority: channel?.priority ?? 0,
    weight: channel?.weight ?? 1,
    abilities: channel?.abilities.map(a => [a.groupName, a.model, a.enabled].join(',')).join('\n') ?? ''
  })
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
      id: edit.value?.id,
      name: form.name,
      type: form.type,
      baseUrl: form.baseUrl,
      apiKey: form.apiKey || undefined,
      priority: form.priority,
      weight: form.weight,
      abilities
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
  <header class="page-head">
    <div>
      <h1>上游渠道</h1>
      <p>管理多厂商上游实例、优先级档位与加权分流比例，实时监控三态熔断器健康度。</p>
    </div>
    <button v-if="!show" class="primary" @click="editor(null)">新建渠道</button>
  </header>

  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
  <p v-if="notice" class="feedback success" role="status">{{ notice }}</p>

  <form v-if="show" class="panel editor" @submit.prevent="save">
    <div>
      <h2>{{ edit ? '编辑渠道与能力绑定' : '新建上游渠道' }}</h2>
      <p class="muted">上游密钥采用 AES-GCM 认证加密落库；优先级数值越大越优先选用，同优先级内按权重随机分流。</p>
    </div>
    <div class="fields">
      <div class="field">
        <label>渠道名称<input v-model="form.name" required maxlength="64" placeholder="例如：主用渠道"></label>
      </div>
      <div class="field">
        <label>提供方<select v-model="form.type"><option value="mock">Mock</option><option value="openai">OpenAI</option><option value="deepseek">DeepSeek</option></select></label>
      </div>
      <div class="field">
        <label>上游 Base URL<input v-model="form.baseUrl" type="url" required maxlength="255" placeholder="http://mock-upstream:8081/v1"></label>
      </div>
      <div class="field">
        <label>上游 API Key<input v-model="form.apiKey" type="password" autocomplete="new-password" :required="!edit" :placeholder="edit ? '留空保留当前已加密凭据' : '提交后使用环境密钥加密存储'"></label>
      </div>
      <div class="field">
        <label>优先级<input v-model.number="form.priority" type="number" min="-2147483648" max="2147483647" required></label>
      </div>
      <div class="field">
        <label>权重<input v-model.number="form.weight" type="number" min="0" max="2147483647" required></label>
      </div>
      <div class="field wide">
        <label>模型能力<textarea v-model="form.abilities" required rows="3" placeholder="default,mock-fast,1"></textarea></label>
        <span class="field-hint">每行一项，格式为“分组,模型”或“分组,模型,开关（1 启用 / 0 停用）”。</span>
      </div>
    </div>
    <div class="form-actions">
      <button class="primary" :disabled="busy">{{ busy ? '保存中…' : '保存渠道' }}</button>
      <button type="button" class="secondary" @click="show = false; form.apiKey = ''">取消</button>
    </div>
  </form>

  <section class="panel">
    <div class="section-head">
      <div>
        <h2>渠道与熔断状态</h2>
        <p>共 {{ rows.length }} 个上游渠道，修改配置后自动刷新内存路由快照。</p>
      </div>
      <button class="secondary" :disabled="busy" @click="run(refresh)">刷新状态</button>
    </div>
    <div class="table-wrap" tabindex="0">
      <table>
        <thead>
          <tr>
            <th>渠道与端点</th>
            <th>提供方</th>
            <th>绑定模型能力</th>
            <th>优先级 / 权重</th>
            <th>运行状态</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.id">
            <td>
              <strong>{{ row.name }}</strong>
              <small class="mono">{{ row.baseUrl }}</small>
            </td>
            <td>{{ row.type }}</td>
            <td>
              <span v-for="a in row.abilities" :key="a.groupName + a.model" class="ability">
                {{ a.groupName }} / <strong>{{ a.model }}</strong>{{ a.enabled ? '' : '（停用）' }}
              </span>
            </td>
            <td>{{ row.priority }} / {{ row.weight }}</td>
            <td>
              <span class="status-pill" :class="row.status !== 1 ? 'inactive' : row.circuitState === 'CLOSED' ? 'healthy' : 'attention'">
                {{ row.status !== 1 ? '已停用' : state[row.circuitState] }}
              </span>
              <small v-if="row.healthSamples > 0 && row.ewmaLatencyMs !== null" class="muted">
                EWMA {{ row.ewmaLatencyMs }} ms · 错误 {{ ((row.ewmaErrorRate ?? 0) * 100).toFixed(1) }}% ({{ row.healthSamples }})
              </small>
            </td>
            <td>
              <div class="row-actions">
                <button class="text-button" :disabled="busy" @click="probe(row)">连接测试</button>
                <button class="text-button" @click="editor(row)">编辑</button>
                <button class="text-button" :class="row.status === 1 ? 'remove' : ''" :disabled="busy" @click="toggle(row)">
                  {{ row.status === 1 ? '停用' : '启用' }}
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
      <p v-if="!rows.length" class="empty">{{ busy ? '正在读取渠道…' : '尚未配置任何上游渠道。请先新建渠道并为所服务的模型设定计费价格。' }}</p>
    </div>
  </section>
</template>
