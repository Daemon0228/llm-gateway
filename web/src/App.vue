<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, session, useTask, type Session } from './api'
import Overview from './Overview.vue'
import Keys from './Keys.vue'
import Batches from './Batches.vue'
import Records from './Records.vue'
import Channels from './Channels.vue'
import Prices from './Prices.vue'
import Budget from './Budget.vue'
import Reconcile from './Reconcile.vue'

const batchEnabled = import.meta.env.VITE_BATCH_ENABLED === 'true'
const batchKey = ref(''), lastBatch = ref('')
const menu = [
  { key: 'usage', label: '用量总览', icon: 'M4 18V8m5 10V4m5 14v-7m5 7v-4' },
  { key: 'keys', label: 'API Keys', icon: 'M15 7a4 4 0 1 1-7.4 2.1L3 13.7V17h3.3l1.4-1.4v-1.9h1.9l1.3-1.3A4 4 0 0 1 15 7Z' },
  ...(batchEnabled ? [{ key: 'batches', label: '批量任务', icon: 'M3 5h3v3H3zM10 6.5h11M3 11h3v3H3zM10 12.5h11M3 17h3v3H3zM10 18.5h11' }] : []),
  { key: 'logs', label: '调用日志', icon: 'M4 6h16M4 12h16M4 18h10' },
  { key: 'ledger', label: '额度流水', icon: 'M5 4h14v16H5zM8 9h8M8 13h8M8 17h5' },
]
const management = [
  { key: 'channels', label: '上游渠道', min: 10, icon: 'M4 7h6l3 5h7M4 17h6l3-5' },
  { key: 'prices', label: '模型价格', min: 10, icon: 'M12 3v18M16 7.5c0-1.7-1.8-3-4-3s-4 1.3-4 3 1.8 2.8 4 3.3 4 1.6 4 3.4-1.8 3.1-4 3.1-4-1.4-4-3.1' },
  { key: 'budgets', label: '部门预算', min: 5, icon: 'M3 20h18M5 20V8l7-4 7 4v12M9 12h6M9 16h6' },
  { key: 'reconcile', label: '对账差异', min: 10, icon: 'M9 12l2 2 4-4m5 2a8 8 0 1 1-16 0 8 8 0 0 1 16 0Z' },
]
const adminMenu = computed(() => management.filter(item => (session.value?.user.role ?? 0) >= item.min))
const role = computed(() => session.value?.user.role === 10 ? '平台管理员' : session.value?.user.role === 5 ? '部门负责人' : '员工')
const current = ref('usage'), requestFilter = ref('')
const username = ref(''), password = ref('')
const { busy, error, run } = useTask()
const labels = Object.fromEntries([...menu, ...management].map(item => [item.key, item.label]))

function login() {
  return run(async () => {
    session.value = await api<Session>('/api/auth/login', 'POST', { username: username.value, password: password.value })
    password.value = ''
  })
}
function navigate(key: string, id = '') {
  if (key !== 'batches') batchKey.value = ''
  requestFilter.value = id
  current.value = key
}
watch(session, () => { lastBatch.value = ''; navigate('usage') })
</script>

<template>
  <div v-if="!session" class="login-screen">
    <section class="login-stage" aria-label="平台概览">
      <div class="brand">
        <span class="brand-mark" aria-hidden="true">
          <svg viewBox="0 0 20 20" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
            <path d="M4 10h4l2.5-4.5L13 14.5 15.5 10H18" />
          </svg>
        </span>
        <strong>LLM Gateway</strong>
      </div>

      <div class="login-headline">
        <h2>企业级模型路由与三级预算账务中枢</h2>
        <p>集中托管多厂商上游凭证，按部门、个人与 Key 三级核算每一笔 Token 预扣与结算流水。</p>
      </div>

      <div class="pipeline-schematic" aria-hidden="true">
        <div class="pipeline-node">
          <strong>三级额度准入</strong>
          <span>部门 · 个人 · Key</span>
          <span>双维滑动窗口限流</span>
        </div>
        <div class="pipeline-arrow">
          <svg viewBox="0 0 22 14" fill="none" stroke="currentColor" stroke-width="1.5">
            <path d="M1 7h18m0 0-4-4m4 4-4 4" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </div>
        <div class="pipeline-node">
          <strong>优先级与权重选路</strong>
          <span>同档按权重随机分流</span>
          <span>三态熔断与半开试探</span>
        </div>
        <div class="pipeline-arrow">
          <svg viewBox="0 0 22 14" fill="none" stroke="currentColor" stroke-width="1.5">
            <path d="M1 7h18m0 0-4-4m4 4-4 4" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </div>
        <div class="pipeline-node final">
          <strong>幂等结算对账</strong>
          <span>实扣多退少补</span>
          <span>每日凌晨跨级核账</span>
        </div>
      </div>

      <div class="login-stage-footer">
        <span>兼容 OpenAI SDK 与 Coding Agent Harness</span>
        <a href="/swagger-ui/index.html" target="_blank" rel="noopener">查看管理 API 文档 ↗</a>
      </div>
    </section>

    <section class="login-sheet">
      <form class="login-form" @submit.prevent="login">
        <div class="login-form-head">
          <h1>登录管理台</h1>
          <p class="muted">输入平台分配的账号与密码以进入工作区。</p>
        </div>
        <div class="field">
          <label>账号<input v-model="username" name="username" autocomplete="username" required autofocus></label>
        </div>
        <div class="field">
          <label>密码<input v-model="password" name="password" type="password" autocomplete="current-password" required></label>
        </div>
        <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
        <button class="primary" :disabled="busy">{{ busy ? '正在登录…' : '登录' }}</button>
      </form>
    </section>
  </div>

  <div v-else class="shell">
    <aside class="sidebar">
      <div class="brand">
        <span class="brand-mark" aria-hidden="true">
          <svg viewBox="0 0 20 20" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
            <path d="M4 10h4l2.5-4.5L13 14.5 15.5 10H18" />
          </svg>
        </span>
        <strong>LLM Gateway</strong>
      </div>
      <nav aria-label="管理台">
        <div class="nav-group">
          <span>我的工作区</span>
          <button v-for="item in menu" :key="item.key" :aria-current="current === item.key ? 'page' : undefined" @click="navigate(item.key)">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path :d="item.icon" />
            </svg>
            {{ item.label }}
          </button>
        </div>
        <div v-if="adminMenu.length" class="nav-group">
          <span>平台管理</span>
          <button v-for="item in adminMenu" :key="item.key" :aria-current="current === item.key ? 'page' : undefined" @click="navigate(item.key)">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path :d="item.icon" />
            </svg>
            {{ item.label }}
          </button>
        </div>
      </nav>
      <div class="sidebar-footer">
        <a class="docs-link" href="/swagger-ui/index.html" target="_blank" rel="noopener">
          <span>OpenAPI 接口文档</span>
          <span aria-hidden="true">↗</span>
        </a>
      </div>
    </aside>

    <div class="workspace">
      <div class="topbar">
        <span class="breadcrumb">管理台 <span>/</span> <strong>{{ labels[current] }}</strong></span>
        <div class="identity">
          <strong>{{ session.user.username }}</strong>
          <span class="identity-sep" aria-hidden="true">·</span>
          <span class="identity-meta">{{ role }}（部门 {{ session.user.deptId }}）</span>
          <button class="ghost" @click="session = null">退出</button>
        </div>
      </div>
      <main>
        <Overview v-if="current === 'usage'" @open-logs="navigate('logs')" />
        <Keys v-else-if="current === 'keys'" :batch-enabled="batchEnabled"
              @open-batch="key => { batchKey = key; navigate('batches') }" />
        <Batches v-else-if="current === 'batches' && batchEnabled" :initial-key="batchKey" :last-id="lastBatch"
                 @remember="id => lastBatch = id" @open-keys="navigate('keys')" @open-ledger="id => navigate('ledger', id)" />
        <Records v-else-if="current === 'logs' || current === 'ledger'" :key="current + requestFilter"
                 :mode="current" :initial-id="requestFilter" @open-ledger="id => navigate('ledger', id)" />
        <Channels v-else-if="current === 'channels'" />
        <Prices v-else-if="current === 'prices'" />
        <Budget v-else-if="current === 'budgets'" :is-admin="session.user.role === 10" />
        <Reconcile v-else-if="current === 'reconcile'" />
      </main>
    </div>
  </div>
</template>
