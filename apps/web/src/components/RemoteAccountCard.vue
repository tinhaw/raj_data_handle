<script setup lang="ts">
import { ArrowDown, CopyDocument, Edit, Refresh } from '@element-plus/icons-vue'
import { computed } from 'vue'
import type { RemoteAccount, TotpCodeItem } from '../types'
import RemoteAccountEnabledSwitch from './RemoteAccountEnabledSwitch.vue'
import RemoteAccountDefaultSwitch from './RemoteAccountDefaultSwitch.vue'

const props = defineProps<{
  account: RemoteAccount
  canManage: boolean
  sessionState: string
  coolingDown: boolean
  busyOperation?: string
  readBusy?: boolean
  deleteBusy?: boolean
  enabledBusy?: boolean
  defaultBusy?: boolean
  saving: boolean
  totpItem?: TotpCodeItem
  totpRemaining?: number
  totpLoading?: boolean
  totpError?: string
}>()
const emit = defineEmits<{
  check: []
  relogin: []
  edit: []
  policy: []
  preset: []
  remove: []
  claimRead: [enabled: boolean]
  redemptionDelete: [enabled: boolean]
  copyUsername: []
  copyTotp: []
  enabled: [enabled: boolean]
  defaultAccount: [enabled: boolean]
}>()

const totpAvailable = computed(() => props.totpItem?.status === 'available'
  && Boolean(props.totpItem.code) && (props.totpRemaining || 0) > 0 && !props.totpLoading)
const totpMessage = computed(() => {
  if (props.totpLoading) return '正在刷新…'
  if (props.totpError) return props.totpError
  if (!props.account.sourceEnabled) return '盘口已停用'
  if (props.totpItem?.message) return props.totpItem.message
  return '等待刷新…'
})

function displayTime(value: string | null): string {
  return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
}
function sessionTone() {
  if (props.sessionState === '会话可用') return 'success'
  if (props.sessionState === '连接异常') return 'danger'
  if (props.coolingDown) return 'warning'
  return 'info'
}
function connectionDisabled(): boolean {
  return Boolean(props.busyOperation) || props.coolingDown || !props.account.enabled
    || !props.account.sourceEnabled || !props.account.credentialConfigured
}
function settingsCommand(command: string): void {
  if (command === 'edit') emit('edit')
  if (command === 'policy') emit('policy')
  if (command === 'preset') emit('preset')
  if (command === 'remove') emit('remove')
}
</script>

<template>
  <article class="remote-account-card" :aria-label="`${account.sourceDisplayName} · ${account.loginUsername || account.displayName}`">
    <header class="account-heading">
      <div class="account-identity">
        <h3>
          <button v-if="account.loginUsername" type="button" class="account-copy-target"
            title="双击复制账号；也可按 Enter 复制" :aria-label="`双击复制远端账号 ${account.loginUsername}`"
            @dblclick="emit('copyUsername')" @click="$event.detail === 0 && emit('copyUsername')"
          >{{ account.loginUsername }}</button>
          <template v-else>{{ account.displayName }}</template>
        </h3>
        <span v-if="account.displayName !== account.loginUsername" class="account-display-name">{{ account.displayName }}</span>
      </div>
      <div class="account-badges">
        <RemoteAccountDefaultSwitch :account="account" :can-manage="canManage" :loading="defaultBusy"
          @change="emit('defaultAccount', $event)" />
        <RemoteAccountEnabledSwitch :account="account" :can-manage="canManage" :loading="enabledBusy"
          @change="emit('enabled', $event)" />
        <el-tag :type="account.credentialConfigured ? 'success' : 'warning'" effect="plain">{{ account.credentialConfigured ? '凭据已配置' : '凭据未配置' }}</el-tag>
        <el-tag v-if="account.credentialMode === 'LEGACY_SOURCE'" type="warning">待重新配置</el-tag>
      </div>
    </header>

    <div class="account-details-grid" :class="{ 'has-totp': canManage }">
      <section class="account-detail" aria-label="登录会话">
        <div class="detail-heading"><h4>登录会话</h4><el-tag :type="sessionTone()" size="small">{{ sessionState }}</el-tag></div>
        <dl class="account-facts">
          <div><dt>最近登录</dt><dd>{{ displayTime(account.lastLoggedInAt) }}</dd></div>
          <div><dt>{{ account.sessionExpiryEstimated ? '预计有效至' : '会话有效至' }}</dt><dd>{{ displayTime(account.sessionExpiresAt) }}</dd></div>
          <div><dt>最近检测</dt><dd>{{ displayTime(account.lastTestedAt) }}{{ account.lastTestStatus ? (account.lastTestStatus === 'SUCCESS' ? ' · 正常' : ' · 失败') : '' }}</dd></div>
        </dl>
      </section>
      <section v-if="canManage" class="account-detail totp-detail" aria-label="TOTP 六位验证码">
        <div class="detail-heading"><h4>TOTP 六位码</h4></div>
        <div class="totp-code-row">
          <button type="button" class="account-copy-target totp-code" :disabled="!totpAvailable"
            :aria-label="`双击复制 ${account.loginUsername || account.displayName} 的 TOTP 验证码`"
            title="双击复制验证码；也可按 Enter 复制"
            @dblclick="emit('copyTotp')" @click="$event.detail === 0 && emit('copyTotp')"
          >{{ totpAvailable ? totpItem?.code : '••••••' }}</button>
          <el-button :icon="CopyDocument" text circle :disabled="!totpAvailable"
            :aria-label="`复制 ${account.loginUsername || account.displayName} 的 TOTP 验证码`"
            title="复制验证码" @click="emit('copyTotp')" />
        </div>
        <p class="detail-help totp-countdown" :class="{ 'is-expiring': totpAvailable && (totpRemaining || 0) <= 5 }">
          {{ totpAvailable ? `${totpRemaining} 秒后刷新 · 双击复制` : totpMessage }}
        </p>
      </section>
      <section class="account-detail claim-read-detail" aria-label="领取统计读取">
        <div class="detail-heading"><h4>领取统计读取</h4><span class="detail-caption">本地授权</span></div>
        <div class="claim-read-control">
          <el-switch
            :model-value="Boolean(account.capabilities.ERP_REDEMPTION_CLAIM_READ)"
            :loading="readBusy"
            :disabled="!canManage"
            :aria-label="`${account.sourceDisplayName} · ${account.loginUsername || account.displayName}的领取统计读取授权`"
            @change="emit('claimRead', Boolean($event))"
          />
          <span>{{ account.capabilities.ERP_REDEMPTION_CLAIM_READ ? '已授权' : '未授权' }}</span>
        </div>
        <p class="detail-help">允许本项目读取该账号的兑换码领取记录；远端权限在实际请求时校验。</p>
        <div class="detail-heading deletion-heading"><h4>兑换码永久删除</h4><span class="detail-caption">独立授权</span></div>
        <div class="claim-read-control">
          <el-switch
            :model-value="Boolean(account.capabilities.ERP_REDEMPTION_DELETE)"
            :loading="deleteBusy"
            :disabled="!canManage || deleteBusy"
            :aria-label="`${account.sourceDisplayName} · ${account.loginUsername || account.displayName}的兑换码永久删除授权`"
            @change="emit('redemptionDelete', Boolean($event))"
          />
          <span>{{ account.capabilities.ERP_REDEMPTION_DELETE ? '已授权' : '未授权' }}</span>
        </div>
        <p class="detail-help">允许通过本系统永久删除远端兑换码配置。每次删除仍需预检并确认具体范围。</p>
      </section>
      <section class="account-detail" aria-label="自动登录策略">
        <div class="detail-heading"><h4>自动登录</h4></div>
        <dl class="account-facts">
          <div><dt>过期重登</dt><dd>{{ account.autoRelogin ? '开启（按需）' : '关闭' }}</dd></div>
          <div><dt>定时重登</dt><dd>{{ account.reloginIntervalHours === null ? '关闭' : `每 ${Number(account.reloginIntervalHours.toFixed(2))} 小时` }}</dd></div>
          <div v-if="account.nextReloginAt"><dt>下次计划</dt><dd>{{ displayTime(account.nextReloginAt) }}</dd></div>
        </dl>
      </section>
    </div>

    <div v-if="account.sessionLastError || coolingDown" class="account-connection-notice" role="status">
      <p v-if="account.sessionLastError" class="connection-error">{{ account.sessionLastError }}</p>
      <p v-if="coolingDown">登录冷却中，可重试时间：{{ displayTime(account.loginRetryAfter) }}</p>
    </div>

    <footer v-if="canManage" class="account-actions">
      <div class="connection-actions">
        <el-button :icon="Refresh" :loading="busyOperation === 'CHECK'" :disabled="connectionDisabled()" @click="emit('check')">检测连接</el-button>
        <el-button :loading="busyOperation === 'RELOGIN'" :disabled="connectionDisabled()" @click="emit('relogin')">重新登录</el-button>
      </div>
      <el-dropdown trigger="click" @command="settingsCommand">
        <el-button :icon="Edit">账号设置<el-icon class="settings-arrow"><ArrowDown /></el-icon></el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="edit">配置账号</el-dropdown-item>
            <el-dropdown-item command="policy">登录设置</el-dropdown-item>
            <el-dropdown-item command="preset">标签/档位</el-dropdown-item>
            <el-dropdown-item v-if="account.credentialMode === 'LEGACY_SOURCE'" command="remove" divided :disabled="saving">删除历史账号</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </footer>
  </article>
</template>

<style scoped>
.remote-account-card {
  min-width: 0;
  border: 1px solid var(--border);
  border-radius: 12px;
  background: var(--surface);
  overflow: hidden;
}
.account-heading { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 12px; padding: 16px 20px; }
.account-identity, .account-badges { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; min-width: 0; }
.account-identity h3 { margin: 0; font-size: 16px; line-height: 1.5; font-weight: 650; color: var(--ink-strong); overflow-wrap: anywhere; }
.account-copy-target { appearance: none; border: 0; border-radius: 4px; padding: 0; background: transparent; font: inherit; color: inherit; text-align: left; cursor: copy; overflow-wrap: anywhere; user-select: text; }
.account-copy-target:hover { color: var(--el-color-primary); }
.account-copy-target:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 4px; }
.account-copy-target:disabled { color: var(--ink-muted); cursor: default; }
.account-display-name, .detail-caption { color: var(--ink-muted); font-size: 12px; overflow-wrap: anywhere; }
.account-details-grid { display: grid; grid-template-columns: 1.3fr 1fr 1fr; border-top: 1px solid var(--border); }
.account-details-grid.has-totp { grid-template-columns: minmax(0, 1.3fr) minmax(156px, .8fr) repeat(2, minmax(0, 1fr)); }
.totp-code-row { display: flex; align-items: center; gap: 4px; }
.totp-code { color: var(--ink-strong); font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 22px; font-weight: 600; font-variant-numeric: tabular-nums; letter-spacing: .08em; white-space: nowrap; min-height: 40px; }
.totp-code-row .el-button { margin-left: 0; flex-shrink: 0; }
.totp-countdown { font-variant-numeric: tabular-nums; }
.totp-countdown.is-expiring { color: var(--el-color-warning); }
.account-detail { min-width: 0; padding: 16px 20px; }
.account-detail + .account-detail { border-left: 1px solid var(--border); }
.detail-heading { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-bottom: 12px; min-height: 24px; }
.detail-heading h4 { margin: 0; font-size: 13px; font-weight: 600; color: var(--ink-strong); }
.deletion-heading { margin-top: 16px; }
.account-facts { margin: 0; display: grid; gap: 8px; font-size: 12px; line-height: 1.6; font-variant-numeric: tabular-nums; }
.account-facts > div { display: flex; flex-wrap: wrap; gap: 4px 12px; }
.account-facts dt { color: var(--ink-muted); }
.account-facts dd { margin: 0; color: var(--ink); overflow-wrap: anywhere; }
.claim-read-control { display: flex; align-items: center; gap: 12px; color: var(--ink-strong); font-size: 13px; }
.detail-help { color: var(--ink-muted); font-size: 12px; line-height: 1.7; margin: 8px 0 0; }
.account-connection-notice { padding: 12px 20px; background: var(--el-color-warning-light-9); font-size: 12px; color: var(--el-color-warning); overflow-wrap: anywhere; }
.account-connection-notice p { margin: 0; line-height: 1.7; }
.account-connection-notice .connection-error { color: var(--el-color-danger); }
.account-actions { display: flex; justify-content: space-between; flex-wrap: wrap; align-items: center; gap: 12px; padding: 12px 20px; border-top: 1px solid var(--border); }
.connection-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.account-actions :deep(.el-button) { margin-left: 0; min-height: 36px; }
.settings-arrow { margin-left: 8px; }
@media (max-width: 1280px) {
  .account-details-grid, .account-details-grid.has-totp { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .account-detail:nth-child(2n + 1) { border-left: 0; }
  .account-detail:nth-child(n + 3) { border-top: 1px solid var(--border); }
  .account-detail:last-child:nth-child(odd) { grid-column: 1 / -1; }
}
@media (max-width: 640px) {
  .account-heading, .account-detail { padding: 16px; }
  .account-details-grid, .account-details-grid.has-totp { grid-template-columns: 1fr; }
  .account-detail + .account-detail { border-left: 0; border-top: 1px solid var(--border); }
  .account-detail:last-child { grid-column: auto; }
  .account-actions { padding: 12px 16px; }
  .account-actions :deep(.el-button) { min-height: 40px; }
}
</style>
