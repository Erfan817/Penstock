import { defineStore } from 'pinia'
import { ref, shallowRef } from 'vue'
import { createAuth, type Credentials, type Session } from '../api/auth'
import { AdminError, describe } from '../api/admin'

export const useSession = defineStore('session', () => {
  const auth = createAuth()
  const current = shallowRef<Session>()
  const ready = ref(false)
  const restoreFailed = ref(false)
  const busy = ref(false)
  const error = ref('')
  const notice = ref('')
  const retryAt = ref(0)
  let timer: ReturnType<typeof setTimeout>
  let restoring: Promise<void> | undefined

  function clear(message: string) {
    clearTimeout(timer)
    auth.clear()
    current.value = undefined
    notice.value = message
    error.value = ''
  }

  function expire() {
    if (current.value && Date.parse(current.value.expiresAt) <= Date.now()) {
      clear('会话已过期，请重新登录。')
    }
  }

  function invalidate() {
    if (current.value) clear('会话已失效，请重新登录。')
  }

  function enter(session: Session) {
    clearTimeout(timer)
    current.value = session
    notice.value = ''
    timer = setTimeout(expire, Math.max(0, Date.parse(session.expiresAt) - Date.now()))
    expire()
  }

  async function restore() {
    if (restoring) return restoring
    if (busy.value) return
    error.value = ''
    busy.value = true
    const previous = current.value
    restoring = auth.me().then(session => {
      // An expired or rejected session must not be revived by an earlier /me response.
      if (current.value !== previous) auth.clear()
      else enter(session)
    }).catch((cause) => {
      if (current.value !== previous) return
      if (cause instanceof AdminError && cause.status === 401) {
        clear(current.value ? '会话已失效，请重新登录。' : '')
      } else {
        clear('')
        error.value = describe(cause)
      }
    }).finally(() => {
      restoreFailed.value = !!error.value
      ready.value = true
      busy.value = false
      restoring = undefined
    })
    return restoring
  }

  async function login(credentials: Credentials) {
    if (busy.value || Date.now() < retryAt.value || current.value) return
    error.value = notice.value = ''
    busy.value = true
    try {
      enter(await auth.login(credentials))
    } catch (cause) {
      error.value = describe(cause)
      if (cause instanceof AdminError && cause.retryAfter) retryAt.value = Date.now() + cause.retryAfter * 1000
    } finally {
      busy.value = false
    }
  }

  async function logout() {
    if (busy.value || !current.value) return
    busy.value = true
    error.value = ''
    try {
      await auth.logout()
      clear('已安全退出。')
    } catch (cause) {
      if (cause instanceof AdminError && cause.status === 401) invalidate()
      else if (current.value) error.value = `未能确认退出。${describe(cause)}`
    } finally {
      busy.value = false
    }
  }

  return { current, ready, restoreFailed, busy, error, notice, retryAt, restore, login, logout, expire, invalidate }
})
