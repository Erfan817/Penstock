<script setup lang="ts">
import { useSession } from '../stores/session'
import UiIcon from '../components/UiIcon.vue'

const session = useSession()
</script>

<template>
  <section v-if="session.current">
    <p class="eyebrow">ACCESS SCOPE</p>
    <h1>{{ $route.meta.title }}</h1>
    <div class="panel">
      <h2 class="panel-title"><UiIcon name="layers" /> {{ session.current.identity.tenantId ? '绑定租户' : '全局管理权限' }}</h2>
      <dl>
        <dt>授权账号</dt><dd>{{ session.current.identity.username }}</dd>
        <dt>角色标识</dt><dd><code>{{ session.current.identity.role }}</code></dd>
        <dt>租户 ID</dt><dd><code>{{ session.current.identity.tenantId ?? '不绑定单个租户' }}</code></dd>
      </dl>
      <footer class="muted">
        {{ session.current.identity.tenantId ? '账号仅可访问所属租户。如绑定有误，请联系平台管理员。' : '管理员账号不限于单个租户，具体操作仍需服务端授权。' }}
      </footer>
    </div>
  </section>
</template>
