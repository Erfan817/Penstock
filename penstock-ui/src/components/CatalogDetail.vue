<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NButton, NSpin } from 'naive-ui'
import { getChannel, getModel } from '../api/catalog'
import type { Channel, LogicalModel } from '../api/generated'
import { useCatalogQuery } from '../composables/useCatalogQuery'
import UiIcon from './UiIcon.vue'

const props = defineProps<{ item: LogicalModel | Channel }>()
const emit = defineEmits<{
  close: []
  channels: [model: LogicalModel]
  denied: [status: 401 | 403]
}>()
const dialog = ref<HTMLDialogElement>()
const { data, loading, error, retry } = useCatalogQuery<LogicalModel | Channel>(
  signal => 'channelId' in props.item ? getChannel(props.item.id, signal) : getModel(props.item.id, signal),
  status => emit('denied', status),
)
onMounted(() => dialog.value?.showModal())
</script>

<template>
  <dialog ref="dialog" class="catalog-detail" aria-labelledby="detail-heading"
    @close="emit('close')" @keydown.esc.stop>
    <div class="detail-heading">
      <h2 id="detail-heading">{{ 'channelId' in item ? '渠道详情' : '模型详情' }}</h2>
      <button class="icon-button" aria-label="关闭详情" autofocus @click="dialog?.close()"><UiIcon name="close" /></button>
    </div>
    <div v-if="loading" class="catalog-state" role="status"><NSpin :delay="300" description="正在读取详情…" /></div>
    <div v-else-if="error" class="catalog-state" role="alert">
      <p>{{ error }}</p>
      <NButton @click="retry">重试</NButton>
    </div>
    <template v-else-if="data">
      <dl>
        <template v-if="'channelId' in data">
          <dt>渠道 ID</dt><dd><code>{{ data.channelId }}</code></dd>
          <dt>所属模型</dt><dd><code>{{ data.logicalModelName }}</code></dd>
          <dt>协议</dt><dd><code>{{ data.protocol }}</code></dd>
          <dt>模型目录 ID</dt><dd><code>{{ data.logicalModelId }}</code></dd>
          <dt>渠道目录 ID</dt><dd><code>{{ data.id }}</code></dd>
        </template>
        <template v-else>
          <dt>模型名称</dt><dd><code>{{ data.name }}</code></dd>
          <dt>输出上限</dt><dd><code>{{ data.maxOutputTokens.toLocaleString('zh-CN') }}</code> Token</dd>
          <dt>渠道数</dt><dd><code>{{ data.channelCount }}</code></dd>
          <dt>模型目录 ID</dt><dd><code>{{ data.id }}</code></dd>
        </template>
      </dl>
      <footer>
        <span class="muted">启动快照 · 只读</span>
        <NButton v-if="!('channelId' in data)" type="primary" @click="emit('channels', data)">
          查看渠道 <UiIcon name="arrow" />
        </NButton>
      </footer>
    </template>
  </dialog>
</template>
