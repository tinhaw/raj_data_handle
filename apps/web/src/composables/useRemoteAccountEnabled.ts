import { ElMessage } from 'element-plus'
import { reactive, type Ref } from 'vue'

import { apiErrorMessage } from '../api/client'
import { updateRemoteAccount } from '../api/remoteAccounts'
import type { RemoteAccount } from '../types'

export function useRemoteAccountEnabled(
  accounts: Ref<RemoteAccount[]>,
  canManage: Ref<boolean>,
  onUpdated: () => void,
) {
  const enabledBusy = reactive<Record<string, boolean>>({})

  async function setAccountEnabled(account: RemoteAccount, enabled: boolean): Promise<void> {
    const current = accounts.value.find(item => item.id === account.id)
    if (!current || !canManage.value || enabledBusy[current.id] || current.enabled === enabled) return
    if (!enabled && current.isDefault) {
      ElMessage.warning('默认账号不能直接停用，请先将其他账号设为默认账号。')
      return
    }
    if (enabled && !current.credentialConfigured) {
      ElMessage.warning('请先为该账号配置完整的登录凭据。')
      return
    }
    enabledBusy[current.id] = true
    try {
      const updated = await updateRemoteAccount(current.id, { enabled })
      accounts.value = accounts.value.map(item => item.id === current.id ? updated : item)
      onUpdated()
      ElMessage.success(updated.enabled ? '账号已启用。' : '账号已停用。')
    } catch (error) {
      ElMessage.error(apiErrorMessage(error, '账号启用状态保存失败，请刷新确认。'))
    } finally {
      delete enabledBusy[current.id]
    }
  }

  return { enabledBusy, setAccountEnabled }
}
