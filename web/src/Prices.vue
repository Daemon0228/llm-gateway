<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { api, cents, time, useTask, type Price } from './api'
const rows = ref<Price[]>([]), show = ref(false)
const form = reactive({ model: '', input: '', output: '', cached: '' })
const { busy, error, notice, run } = useTask()
async function refresh() { rows.value = await api<Price[]>('/api/admin/prices') }
onMounted(() => run(refresh))
function editor(price?: Price) {
  Object.assign(form, { model: price?.model ?? '', input: String(price?.inputPrice ?? ''),
    output: String(price?.outputPrice ?? ''), cached: String(price?.cachedInputPrice ?? '') })
  show.value = true
}
function save() {
  return run(async () => {
    await api('/api/admin/prices', 'PUT', { model: form.model, inputPrice: form.input,
      outputPrice: form.output, cachedInputPrice: form.cached || null })
    show.value = false
    await refresh()
    notice.value = '模型价格已保存。'
  })
}
</script>
<template>
  <header class="page-head"><div><h1>模型价格</h1><p>给每个模型配置输入、输出和缓存命中的计费单价。</p></div>
    <button v-if="!show" class="primary" @click="editor()">添加模型价格</button></header>
  <p v-if="error" class="feedback error" role="alert">{{ error }}</p><p v-if="notice" class="feedback success" role="status">{{ notice }}</p>
  <form v-if="show" class="panel editor" @submit.prevent="save">
    <h2>设置模型价格</h2><p class="muted">输入单位为微元 / 百万 Token。1 元等于 1,000,000 微元。</p>
    <div class="fields">
      <label>模型<input v-model="form.model" required maxlength="64"></label>
      <label>输入单价<input v-model="form.input" required inputmode="numeric" pattern="[0-9]+"></label>
      <label>输出单价<input v-model="form.output" required inputmode="numeric" pattern="[0-9]+"></label>
      <label>缓存命中输入单价<input v-model="form.cached" inputmode="numeric" pattern="[0-9]+" placeholder="留空沿用输入单价"></label>
    </div>
    <div class="form-actions"><button class="primary" :disabled="busy">{{ busy ? '保存中…' : '保存价格' }}</button><button type="button" class="secondary" @click="show = false">取消</button></div>
  </form>
  <section class="panel">
    <div class="section-head"><h2>价格表</h2><span class="muted">人民币 / 百万 Token</span></div>
    <div class="table-wrap" tabindex="0"><table><thead><tr><th>模型</th><th>输入</th><th>输出</th><th>缓存命中</th><th>更新时间（UTC）</th><th>操作</th></tr></thead>
      <tbody><tr v-for="row in rows" :key="row.model"><td><strong>{{ row.model }}</strong></td><td>{{ cents(row.inputPrice) }}</td><td>{{ cents(row.outputPrice) }}</td><td>{{ row.cachedInputPrice === null ? '同输入' : cents(row.cachedInputPrice) }}</td><td>{{ time(row.updatedAt) }}</td><td><button class="text-button" @click="editor(row)">编辑</button></td></tr></tbody>
    </table><p v-if="!rows.length" class="empty">{{ busy ? '正在读取价格…' : '尚未设置价格。配置单价后，网关才能为该模型预扣和结算。' }}</p></div>
  </section>
</template>
