import { computed, onMounted, onUnmounted, ref, watch, type Ref } from 'vue'

import { apiErrorMessage } from '../api/client'
import { generateRemoteAccountTotpCodes } from '../api/remoteAccounts'
import type { TotpCodeList } from '../types'

export function useRemoteAccountTotp(canManage: Ref<boolean>) {
  const snapshot = ref<TotpCodeList | null>(null)
  const loading = ref(false)
  const error = ref('')
  const clientNow = ref(Date.now())
  let serverOffsetMs = 0
  let retryAfter = 0
  let revision = 0
  let disposed = false
  let timer: ReturnType<typeof setInterval> | undefined
  const items = computed(() => Object.fromEntries(
    (snapshot.value?.items || []).map(item => [item.accountId, item]),
  ))
  function secondsLeft(now: number): number {
    if (!snapshot.value) return 0
    return Math.max(0, Math.ceil((Date.parse(snapshot.value.expiresAt) - now - serverOffsetMs) / 1000))
  }
  const remaining = computed(() => secondsLeft(clientNow.value))

  async function refresh(): Promise<void> {
    if (!canManage.value || disposed) return
    const requestRevision = ++revision
    const requestedAt = Date.now()
    loading.value = true
    error.value = ''
    // Invalidate codes immediately when account settings are reloaded.
    snapshot.value = null
    try {
      const result = await generateRemoteAccountTotpCodes()
      if (disposed || !canManage.value || requestRevision !== revision) return
      // Count request latency against validity so a slow response cannot extend a code's life.
      serverOffsetMs = Date.parse(result.generatedAt) - requestedAt
      snapshot.value = result
      clientNow.value = Date.now()
      retryAfter = Date.now() + 1000
    } catch (cause) {
      if (disposed || requestRevision !== revision) return
      error.value = apiErrorMessage(cause, '验证码加载失败，正在重试。')
      retryAfter = Date.now() + 5000
    } finally {
      if (requestRevision === revision) loading.value = false
    }
  }

  function codeForCopy(accountId: string): string | null {
    const item = items.value[accountId]
    // Check wall time at the interaction as background tabs can pause timers.
    return canManage.value && secondsLeft(Date.now()) > 0 && item?.status === 'available'
      ? item.code : null
  }

  function tick(): void {
    clientNow.value = Date.now()
    if (!document.hidden && !loading.value && remaining.value <= 0 && Date.now() >= retryAfter) void refresh()
  }

  watch(canManage, allowed => {
    if (allowed) void refresh()
    else {
      revision++
      snapshot.value = null
      loading.value = false
      error.value = ''
    }
  })
  onMounted(() => {
    timer = setInterval(tick, 250)
    document.addEventListener('visibilitychange', tick)
    window.addEventListener('focus', tick)
  })
  onUnmounted(() => {
    disposed = true
    revision++
    if (timer) clearInterval(timer)
    document.removeEventListener('visibilitychange', tick)
    window.removeEventListener('focus', tick)
    snapshot.value = null
  })

  return { items, remaining, loading, error, refresh, codeForCopy }
}
