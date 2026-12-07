<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, session, useTask, type Session } from './api'
import Overview from './Overview.vue'
import Keys from './Keys.vue'
import Records from './Records.vue'
import Channels from './Channels.vue'
import Prices from './Prices.vue'
import Budget from './Budget.vue'
import Reconcile from './Reconcile.vue'

const menu = [
  { key: 'usage', label: '用量总览' }, { key: 'keys', label: 'API Keys' },
  { key: 'logs', label: '调用日志' }, { key: 'ledger', label: '额度流水' },
]
const management = [
  { key: 'channels', label: '上游渠道', min: 10 }, { key: 'prices', label: '模型价格', min: 10 },
  { key: 'budgets', label: '部门预算', min: 5 }, { key: 'reconcile', label: '对账差异', min: 10 },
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
function navigate(key: string, id = '') { requestFilter.value = id; current.value = key }
watch(session, () => navigate('usage'))
</script>

<template>
  <div v-if="!session" class="login-screen">
    <div class="login-frame">
      <div class="login-aside">
        <div class="brand"><span class="brand-mark" aria-hidden="true"></span><strong>LLM Gateway</strong></div>
        <div><h2>模型网关管理台</h2><p>配置模型渠道，分配团队预算，查看每笔调用与结算。</p></div>
        <a href="/swagger-ui/index.html" target="_blank" rel="noopener">查看管理 API ↗</a>
      </div>
      <form class="login-form" @submit.prevent="login">
        <h1>登录管理台</h1>
        <p class="muted">使用平台分配的账号登录。</p>
        <label>账号<input v-model="username" name="username" autocomplete="username" required autofocus></label>
        <label>密码<input v-model="password" name="password" type="password" autocomplete="current-password" required></label>
        <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
        <button class="primary" :disabled="busy">{{ busy ? '正在登录…' : '登录' }}</button>
      </form>
    </div>
  </div>
  <div v-else class="shell">
    <aside class="sidebar">
      <div class="brand"><span class="brand-mark" aria-hidden="true"></span><strong>LLM Gateway</strong></div>
      <nav aria-label="管理台">
        <div class="nav-group"><span>我的工作区</span>
          <button v-for="item in menu" :key="item.key" :aria-current="current === item.key ? 'page' : undefined" @click="navigate(item.key)">{{ item.label }}</button>
        </div>
        <div v-if="adminMenu.length" class="nav-group"><span>平台管理</span>
          <button v-for="item in adminMenu" :key="item.key" :aria-current="current === item.key ? 'page' : undefined" @click="navigate(item.key)">{{ item.label }}</button>
        </div>
      </nav>
      <a class="docs-link" href="/swagger-ui/index.html" target="_blank" rel="noopener">API 文档 ↗</a>
    </aside>
    <div class="workspace">
      <div class="topbar">
        <span class="breadcrumb">管理台 <span aria-hidden="true">/</span> {{ labels[current] }}</span>
        <div class="identity"><strong>{{ session.user.username }}</strong><span>{{ role }}</span>
          <button class="ghost" @click="session = null">退出</button></div>
      </div>
      <main>
        <Overview v-if="current === 'usage'" @open-logs="navigate('logs')" />
        <Keys v-else-if="current === 'keys'" />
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
