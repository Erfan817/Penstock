<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue'
import { NButton } from 'naive-ui'
import BrandName from '../components/BrandName.vue'
import FlowLines from '../components/FlowLines.vue'
import UiIcon from '../components/UiIcon.vue'
import { useSession } from '../stores/session'

const session = useSession()
const username = ref('')
const password = ref('')
const validation = ref('')
const now = ref(Date.now())
const remaining = computed(() => Math.max(0, Math.ceil((session.retryAt - now.value) / 1000)))
const interval = setInterval(() => { now.value = Date.now() }, 1000)
onUnmounted(() => clearInterval(interval))
async function submit() {
  if (session.busy || remaining.value) return
  if (!/^[A-Za-z0-9_.@-]{1,64}$/.test(username.value)) {
    validation.value = '请输入 1–64 位用户名，仅支持字母、数字、下划线、点、@ 和连字符。'
    document.getElementById('username')?.focus()
    return
  }
  if (!password.value.trim() || password.value.length > 256) {
    validation.value = '请输入非空密码，最长 256 个字符。'
    document.getElementById('password')?.focus()
    return
  }
  validation.value = ''
  const attempt = session.login({ username: username.value, password: password.value })
  password.value = ''
  await attempt
  now.value = Date.now()
}
</script>

<template>
  <main class="login">
    <section class="cover">
      <BrandName />
      <div class="intro">
        <p class="eyebrow">AI &amp; MCP GATEWAY</p>
        <h1>网关管理控制台</h1>
        <p>使用授权账号，进入你的管理空间。</p>
      </div>
      <FlowLines />
      <div class="cover-foot"><UiIcon name="shield" /> 仅限授权人员访问</div>
    </section>
    <div class="login-content">
      <form novalidate @submit.prevent="submit">
        <p class="eyebrow">PENSTOCK / CONSOLE</p>
        <h2>登录控制台</h2>
        <p class="muted">请输入管理员或租户负责人账号。</p>
        <p v-if="session.notice" role="status" class="notice">{{ session.notice }}</p>
        <label for="username">用户名</label>
        <div class="field">
          <UiIcon name="user" />
          <input id="username" v-model="username" autocomplete="username" autocapitalize="none" spellcheck="false"
            placeholder="输入用户名" aria-describedby="feedback" required :disabled="session.busy">
        </div>
        <label for="password">密码</label>
        <div class="field">
          <UiIcon name="lock" />
          <input id="password" v-model="password" type="password" autocomplete="current-password"
            placeholder="输入密码" aria-describedby="feedback" required :disabled="session.busy">
        </div>
        <div id="feedback" class="feedback">
          <div role="alert">{{ validation || session.error }}</div>
          <span v-if="remaining">请在 {{ remaining }} 秒后重试。</span>
        </div>
        <NButton block type="primary" size="large" attr-type="submit" :loading="session.busy" :disabled="!!remaining || session.busy">
          {{ session.busy ? '登录中…' : '登录' }} <UiIcon name="arrow" />
        </NButton>
        <p class="help"><UiIcon name="clock" /> 会话有效期为 30 分钟，到期后需重新登录。</p>
      </form>
    </div>
  </main>
</template>
