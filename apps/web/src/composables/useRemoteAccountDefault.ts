import { ElMessage } from 'element-plus'
import { reactive, type Ref } from 'vue'
import { apiErrorMessage } from '../api/client'
import { fetchRemoteAccounts, updateRemoteAccount } from '../api/remoteAccounts'
import type { RemoteAccount } from '../types'

export function useRemoteAccountDefault(accounts: Ref<RemoteAccount[]>, canManage: Ref<boolean>) {
  const defaultBusy = reactive<Record<string, boolean>>({})

  async function setDefaultAccount(account: RemoteAccount, enabled: boolean): Promise<void> {
    const current = accounts.value.find(item => item.id === account.id)
    if (!current || !canManage.value || defaultBusy[current.sourceId] || !enabled || current.isDefault) return
    if (!current.enabled) {
      ElMessage.warning('请先启用该账号，再设为默认账号。')
      return
    }
    defaultBusy[current.sourceId] = true
    try {
      const updated = await updateRemoteAccount(current.id, { isDefault: true })
      accounts.value = accounts.value.map(item => item.id === updated.id ? updated
        : item.sourceId === updated.sourceId ? { ...item, isDefault: false } : item)
      ElMessage.success('默认账号已切换。')
    } catch (error) {
      // A lost response may follow a successful save; reconcile before showing state.
      try { accounts.value = await fetchRemoteAccounts() } catch { /* Prompt a manual refresh below. */ }
      ElMessage.error(apiErrorMessage(error, '默认账号切换失败或结果未知，请刷新确认。'))
    } finally {
      delete defaultBusy[current.sourceId]
    }
  }
  return { defaultBusy, setDefaultAccount }
}
