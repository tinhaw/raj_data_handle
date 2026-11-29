<script setup lang="ts">
import { computed } from 'vue'
import type { RemoteAccount } from '../types'

const props = defineProps<{
  account: RemoteAccount
  canManage: boolean
  loading?: boolean
}>()
const emit = defineEmits<{ change: [enabled: boolean] }>()

const blockedReason = computed(() => {
  if (!props.canManage) return '需要远端账号管理权限。'
  if (props.account.isDefault && props.account.enabled) {
    return '默认账号不能直接停用，请先将其他账号设为默认账号。'
  }
  if (!props.account.enabled && !props.account.credentialConfigured) {
    return '请先为该账号配置完整的登录凭据。'
  }
  return ''
})
</script>

<template>
  <div class="account-enabled-control">
    <el-tooltip :content="blockedReason" :disabled="!blockedReason" placement="top">
      <span class="account-enabled-target">
        <el-switch
          :model-value="account.enabled"
          :loading="loading"
          :disabled="Boolean(blockedReason) || loading"
          :aria-label="`${account.sourceDisplayName} · ${account.loginUsername || account.displayName}的账号启用状态`"
          @change="emit('change', Boolean($event))"
        />
      </span>
    </el-tooltip>
    <span class="account-enabled-label">{{ account.enabled ? '已启用' : '已停用' }}</span>
    <small v-if="!account.sourceEnabled" class="account-market-disabled">盘口已停用</small>
  </div>
</template>

<style scoped>
.account-enabled-control { display: flex; flex-direction: column; align-items: center; gap: 4px; }
.account-enabled-target { display: inline-flex; align-items: center; justify-content: center; min-height: 40px; min-width: 40px; }
.account-enabled-label { color: var(--ink); font-size: 12px; line-height: 1.5; }
.account-market-disabled { color: var(--ink-muted); font-size: 12px; line-height: 1.5; }
</style>
