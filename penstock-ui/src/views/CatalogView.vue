<script setup lang="ts">
import { computed, nextTick, ref, shallowRef } from 'vue'
import { useRouter } from 'vue-router'
import { NButton, NSpin } from 'naive-ui'
import { listChannels, listModels, modelOptions } from '../api/catalog'
import type { Channel, LogicalModel, PageChannel, PageLogicalModel } from '../api/generated'
import CatalogDetail from '../components/CatalogDetail.vue'
import UiIcon from '../components/UiIcon.vue'
import { useCatalogQuery } from '../composables/useCatalogQuery'
import { useSession } from '../stores/session'

const session = useSession()
const router = useRouter()
const blocked = ref(false)
function denied(status: 401 | 403) {
  if (blocked.value) return
  blocked.value = true
  if (status === 401) session.invalidate()
  else void router.replace('/403').then(() => session.restore())
}

const channels = ref(false)
const page = ref(1)
const size = ref(20)
const draft = ref('')
const name = ref('')
const modelId = ref('')
const protocol = ref<Channel['protocol'] | ''>('')
const detail = shallowRef<LogicalModel | Channel>()
const filtered = computed(() => channels.value ? !!(modelId.value || protocol.value) : !!name.value)
const results = ref<HTMLElement>()

const { data, loading, error, retry } = useCatalogQuery<PageLogicalModel | PageChannel>(signal => {
  const paging = { page: page.value, size: size.value }
  return channels.value
    ? listChannels({ ...paging, logicalModelId: modelId.value, protocol: protocol.value || undefined }, signal)
    : listModels({ ...paging, name: name.value }, signal)
}, denied)
const { data: options, error: optionError, retry: retryOptions } = useCatalogQuery(
  signal => channels.value ? modelOptions(signal) : undefined, denied,
)
const pages = computed(() => data.value ? Math.ceil(data.value.total / data.value.size) : 0)

function search() {
  name.value = draft.value.trim() ? draft.value : ''
  page.value = 1
  retry()
}

function reset() {
  draft.value = name.value = modelId.value = protocol.value = ''
  page.value = 1
}

function moveToResults() {
  void nextTick(() => {
    results.value?.focus({ preventScroll: true })
    results.value?.scrollIntoView({ block: 'start' })
  })
}

function changePage(number: number) {
  page.value = number
  moveToResults()
}

function showChannels(model?: LogicalModel) {
  detail.value = undefined
  modelId.value = model?.id ?? ''
  protocol.value = ''
  channels.value = true
  page.value = 1
  if (model) moveToResults()
}
</script>

<template>
  <section v-if="!blocked" class="catalog">
    <p class="eyebrow">ROUTING</p>
    <div class="catalog-title">
      <h1>模型与渠道</h1>
      <span><UiIcon name="lock" /> 启动快照 · 只读</span>
    </div>
    <div ref="results" tabindex="-1" class="panel catalog-panel" role="region" aria-label="启动快照">
      <div class="catalog-tabs" role="group" aria-label="切换目录">
        <button :aria-pressed="!channels" @click="if (channels) { channels = false; page = 1 }">
          <UiIcon name="layers" />模型
        </button>
        <button :aria-pressed="channels" @click="!channels && showChannels()">
          <UiIcon name="routing" />渠道
        </button>
        <span role="status" class="muted">
          <template v-if="data">共 <code>{{ data.total }}</code> {{ channels ? '条渠道' : '个模型' }}</template>
        </span>
      </div>

      <form v-if="!channels" class="catalog-tools" role="search" autocomplete="off" @submit.prevent="search">
        <div class="field">
          <UiIcon name="search" />
          <input v-model="draft" type="search" aria-label="模型名称" placeholder="搜索模型名称，区分大小写"
            maxlength="128" spellcheck="false" autocapitalize="none">
        </div>
        <NButton type="primary" attr-type="submit">搜索</NButton>
        <NButton v-if="draft || name" @click="reset">重置</NButton>
      </form>
      <div v-else class="catalog-tools">
        <select v-model="modelId" aria-label="所属模型" :disabled="!options" @change="page = 1">
          <option value="">{{ options ? '全部模型' : optionError ? '模型读取失败' : '正在读取模型…' }}</option>
          <option v-for="model in options" :key="model.id" :value="model.id">{{ model.name }}</option>
        </select>
        <select v-model="protocol" aria-label="协议" @change="page = 1">
          <option value="">全部协议</option>
          <option value="OPENAI">OPENAI</option>
          <option value="ANTHROPIC">ANTHROPIC</option>
        </select>
        <NButton v-if="filtered" @click="reset">重置</NButton>
      </div>
      <div v-if="optionError" class="catalog-tools" role="alert">
        <span>{{ optionError }}</span>
        <NButton @click="retryOptions">重试模型筛选</NButton>
      </div>
      <div v-if="loading" class="catalog-state" role="status"><NSpin :delay="300" description="正在读取目录…" /></div>
      <div v-else-if="error" class="catalog-state" role="alert">
        <p>{{ error }}</p>
        <NButton @click="retry"><UiIcon name="refresh" />重试</NButton>
      </div>
      <template v-else-if="data">
        <div v-if="!data.items.length" class="catalog-state" role="status">
          <UiIcon :name="filtered ? 'search' : 'layers'" />
          <p v-if="filtered">没有匹配的{{ channels ? '渠道' : '模型' }}，请调整筛选条件。</p>
          <p v-else>启动快照中暂无{{ channels ? '渠道' : '模型' }}，请核对当前实例的启动配置。</p>
          <NButton v-if="filtered" @click="reset">清除筛选</NButton>
        </div>
        <table v-else :aria-label="channels ? '渠道列表' : '模型列表'" :class="{ models: !channels }">
          <thead>
            <tr v-if="channels">
              <th scope="col">渠道 ID</th><th scope="col">所属模型</th>
              <th scope="col">协议</th><th scope="col">操作</th>
            </tr>
            <tr v-else>
              <th scope="col">模型名称</th><th scope="col">输出上限（Token）</th>
              <th scope="col">渠道数</th><th scope="col">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in data.items" :key="item.id">
              <template v-if="'channelId' in item">
                <td data-label="渠道 ID"><code>{{ item.channelId }}</code></td>
                <td data-label="所属模型"><code>{{ item.logicalModelName }}</code></td>
                <td data-label="协议"><code class="protocol">{{ item.protocol }}</code></td>
              </template>
              <template v-else>
                <td data-label="模型名称"><code>{{ item.name }}</code></td>
                <td data-label="输出上限（Token）"><code>{{ item.maxOutputTokens.toLocaleString('zh-CN') }}</code></td>
                <td data-label="渠道数"><code>{{ item.channelCount }}</code></td>
              </template>
              <td>
                <div class="row-actions">
                  <button @click="detail = item">详情</button>
                  <button v-if="'name' in item" @click="showChannels(item)">查看渠道 <UiIcon name="arrow" /></button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
        <footer v-if="data.total" class="catalog-pager">
          <select v-model="size" aria-label="每页条数" @change="page = 1">
            <option v-for="count in [20, 50, 100]" :key="count" :value="count">{{ count }} 条 / 页</option>
          </select>
          <div>
            <NButton :disabled="data.page <= 1" @click="changePage(data.page - 1)">上一页</NButton>
            <code aria-live="polite">{{ data.page }} / {{ pages }}</code>
            <NButton :disabled="data.page >= pages" @click="changePage(data.page + 1)">下一页</NButton>
          </div>
        </footer>
      </template>
    </div>
    <CatalogDetail v-if="detail" :item="detail" @close="detail = undefined" @channels="showChannels" @denied="denied" />
  </section>
</template>

<style src="../styles/catalog.css"></style>
