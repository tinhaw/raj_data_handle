<script setup lang="ts">
import { computed } from 'vue'
import type { RemoteAccount } from '../types'

const props = defineProps<{ account: RemoteAccount; canManage: boolean; loading?: boolean }>()
const emit = defineEmits<{ change: [enabled: boolean] }>()
const blockedReason = computed(() => {
  if (!props.canManage) return '需要远端账号管理权限。'
  if (props.account.isDefault) return '请开启同盘口的另一个账号来切换默认账号。'
  if (!props.account.enabled) return '请先启用该账号，再设为默认账号。'
  return ''
})
</script>

<template>
  <div class="account-default-control">
    <el-tooltip :content="blockedReason" :disabled="!blockedReason" placement="top">
      <span class="account-default-target">
        <el-switch :model-value="account.isDefault" :loading="loading" :disabled="Boolean(blockedReason) || loading"
          :aria-label="`${account.sourceDisplayName} · ${account.loginUsername || account.displayName}的默认账号设置`"
          @change="emit('change', Boolean($event))" />
      </span>
    </el-tooltip>
    <span>{{ account.isDefault ? '默认账号' : '备用 / 指定' }}</span>
  </div>
</template>

<style scoped>
.account-default-control { display: flex; flex-direction: column; align-items: center; gap: 4px; color: var(--ink); font-size: 12px; line-height: 1.5; }
.account-default-target { display: inline-flex; align-items: center; justify-content: center; min-height: 40px; min-width: 40px; }
</style>
