<script setup lang="ts">
import { NButton } from 'naive-ui'
import { useSession } from '../stores/session'
import { roleNames } from '../router'
import UiIcon from '../components/UiIcon.vue'
import FlowLines from '../components/FlowLines.vue'

const session = useSession()
const time = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'medium' })
</script>

<template>
  <section v-if="session.current">
    <p class="eyebrow">SESSION</p>
    <h1>当前会话</h1>
    <div class="panel">
      <div class="profile">
        <FlowLines />
        <div class="avatar">{{ session.current.identity.username.slice(0, 1).toUpperCase() }}</div>
        <div>
          <h2>{{ session.current.identity.username }}</h2>
          <span><UiIcon name="shield" /> 已登录</span>
        </div>
      </div>
      <dl>
        <dt>当前角色</dt>
        <dd>{{ roleNames[session.current.identity.role] }} <code>{{ session.current.identity.role }}</code></dd>
        <dt>访问范围</dt>
        <dd>{{ session.current.identity.tenantId ? '仅限本租户' : '全平台' }}</dd>
        <dt>到期时间</dt>
        <dd><time :datetime="session.current.expiresAt">{{ time.format(Date.parse(session.current.expiresAt)) }}</time>（本地时间）</dd>
      </dl>
      <footer>
        <p class="muted">重新检查不会延长会话有效期。</p>
        <NButton :loading="session.busy" @click="session.restore"><UiIcon name="refresh" />重新检查会话</NButton>
      </footer>
    </div>
  </section>
</template>
