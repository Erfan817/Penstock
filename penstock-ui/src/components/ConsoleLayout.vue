<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { NButton } from 'naive-ui'
import { pages, roleNames } from '../router'
import { useSession } from '../stores/session'
import type { Session } from '../api/auth'
import BrandName from './BrandName.vue'
import UiIcon from './UiIcon.vue'

const props = defineProps<{ identity: Session['identity'] }>()
const menu = computed(() => pages.filter(page => page.meta.roles.includes(props.identity.role)))
const session = useSession()
const route = useRoute()
const narrow = matchMedia('(max-width: 1023px)')
const collapsed = ref(narrow.matches)
function resize() { collapsed.value = narrow.matches }
narrow.addEventListener('change', resize)
onUnmounted(() => narrow.removeEventListener('change', resize))
watch(() => route.path, () => { if (narrow.matches) collapsed.value = true })
</script>

<template>
  <div class="console" :class="{ collapsed }" @keydown.esc="collapsed = true">
    <aside id="sidebar">
      <BrandName :compact="collapsed" />
      <nav aria-label="控制台导航">
        <RouterLink v-for="page in menu" :key="page.path" :to="page.path" :title="page.meta.title" :aria-label="page.meta.title">
          <UiIcon :name="page.meta.icon" /><span v-if="!collapsed">{{ page.meta.title }}</span>
        </RouterLink>
      </nav>
    </aside>
    <div class="workspace">
      <header>
        <button class="icon-button" :aria-label="collapsed ? '展开导航' : '折叠导航'" :aria-expanded="!collapsed"
          aria-controls="sidebar" @click="collapsed = !collapsed"><UiIcon name="menu" /></button>
        <div class="crumb">控制台 <span>/</span> <strong>{{ route.meta.title }}</strong></div>
        <div class="account">
          <strong>{{ identity.username }}</strong><span class="muted">{{ roleNames[identity.role] }}</span>
        </div>
        <NButton :disabled="session.busy" @click="session.logout"><UiIcon name="exit" />退出登录</NButton>
      </header>
      <main class="content">
        <div v-if="session.error" class="feedback" role="alert">{{ session.error }}</div>
        <RouterView v-if="route.path !== '/login' && (!route.meta.roles || menu.some(page => page.path === route.path))"
          :key="identity.username" />
      </main>
    </div>
  </div>
</template>
