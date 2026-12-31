import { ref, shallowRef, watchEffect } from 'vue'
import { AdminError, describe } from '../api/admin'

// Each list, selector and detail owns its own lifetime. A cancelled request may
// still finish parsing JSON, so guard both success and failure after awaiting.
export function useCatalogQuery<T>(
  load: (signal: AbortSignal) => Promise<T> | undefined,
  denied: (status: 401 | 403) => void,
) {
  const data = shallowRef<T>()
  const error = ref('')
  const loading = ref(false)
  const attempt = ref(0)

  watchEffect(async onCleanup => {
    void attempt.value
    const controller = new AbortController()
    const { signal } = controller
    onCleanup(() => {
      controller.abort()
      data.value = undefined
    })
    error.value = ''
    try {
      const request = load(signal)
      loading.value = !!request
      const result = await request
      if (!signal.aborted) data.value = result
    } catch (cause) {
      if (signal.aborted) return
      if (cause instanceof AdminError && (cause.status === 401 || cause.status === 403)) denied(cause.status)
      else error.value = describe(cause)
    } finally {
      if (!signal.aborted) loading.value = false
    }
  })

  return { data, error, loading, retry: () => { attempt.value++ } }
}
