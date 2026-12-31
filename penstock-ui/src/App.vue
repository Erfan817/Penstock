<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { NButton, NConfigProvider, NSpin, darkTheme, zhCN } from 'naive-ui'
import ConsoleLayout from './components/ConsoleLayout.vue'
import UiIcon from './components/UiIcon.vue'
import { useSession } from './stores/session'

const session = useSession()
const router = useRouter()
const dark = ref(matchMedia('(prefers-color-scheme: dark)').matches)
try {
  const preference = localStorage.getItem('theme')
  if (preference) dark.value = preference === 'dark'
} catch { /* Storage is optional. */ }
watch(dark, value => { document.documentElement.dataset.theme = value ? 'dark' : 'light' }, { immediate: true })
function toggle() {
  dark.value = !dark.value
  try { localStorage.setItem('theme', dark.value ? 'dark' : 'light') } catch { /* Session-only. */ }
}
const overrides = computed(() => ({ common: {
  primaryColor: dark.value ? '#245ec9' : '#0f4c81', primaryColorHover: '#2563eb',
  primaryColorPressed: '#15457b', borderRadius: '6px', fontFamily: 'inherit',
}, Button: { textColorPrimary: '#fff', textColorHoverPrimary: '#fff', textColorPressedPrimary: '#fff' } }))

watch(() => session.current, (current, previous) => {
  if (previous && !current) void router.replace('/login')
  const path = router.currentRoute.value.path
  if (current && (path === '/login' || (previous && current.identity.role !== previous.identity.role && path !== '/403'))) {
    void router.replace('/session')
  }
})
function resume() {
  if (document.visibilityState === 'visible' && session.current) void session.restore()
}
document.addEventListener('visibilitychange', resume)
onUnmounted(() => document.removeEventListener('visibilitychange', resume))
</script>

<template>
  <NConfigProvider :theme="dark ? darkTheme : null" :locale="zhCN" :theme-overrides="overrides">
    <div v-if="!session.ready" class="center" role="status"><NSpin :delay="300" description="正在确认会话…" /></div>
    <template v-else>
      <button class="theme icon-button" type="button" :aria-label="dark ? '切换浅色主题' : '切换深色主题'" @click="toggle">
        <UiIcon :name="dark ? 'sun' : 'moon'" />
      </button>
      <ConsoleLayout v-if="session.current" :identity="session.current.identity" />
      <main v-else-if="session.restoreFailed" class="center">
        <p role="alert">{{ session.error }}</p>
        <NButton :loading="session.busy" @click="session.restore">重试</NButton>
      </main>
      <RouterView v-else-if="$route.path === '/login'" />
    </template>
  </NConfigProvider>
</template>
