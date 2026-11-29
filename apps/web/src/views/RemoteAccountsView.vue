<script setup lang="ts">
import { ArrowDown, ArrowUp, Plus, Refresh } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import {
  createRemoteAccount,
  deleteLegacyRemoteAccount,
  fetchRemoteTagSnapshot,
  fetchRewardTierPreset,
  fetchRemoteAccounts,
  updateRemoteAccount,
  saveRemoteTagSnapshot,
  saveRewardTierPreset,
  operateAccountConnection,
  saveAccountSessionPolicy,
  updateRemoteAccountCapabilities,
} from '../api/remoteAccounts'
import { fetchAllSources } from '../api/sources'
import { apiErrorMessage } from '../api/client'
import type {
  RemoteAccount,
  RemoteTag,
  RewardTierPresetTier,
  SourceConfig,
} from '../types'
import { hasErpPermission } from '../stores/auth'
import RemoteAccountCard from '../components/RemoteAccountCard.vue'
import { useRemoteAccountTotp } from '../composables/useRemoteAccountTotp'
import { useRemoteAccountEnabled } from '../composables/useRemoteAccountEnabled'
import { useRemoteAccountDefault } from '../composables/useRemoteAccountDefault'

const router = useRouter()
const route = useRoute()
const loading = ref(false)
const saving = ref(false)
const accounts = ref<RemoteAccount[]>([])
const sources = ref<SourceConfig[]>([])
const loadError = ref('')
const expandedMarkets = reactive<Record<string, boolean>>({})
const canManage = computed(() => hasErpPermission('ERP_REMOTE_ACCOUNT_MANAGE'))
const { items: totpItems, remaining: totpRemaining, loading: totpLoading,
  error: totpError, refresh: refreshTotp, codeForCopy } = useRemoteAccountTotp(canManage)
const { enabledBusy, setAccountEnabled } = useRemoteAccountEnabled(
  accounts, canManage, () => { void refreshTotp() },
)
const { defaultBusy, setDefaultAccount } = useRemoteAccountDefault(accounts, canManage)

async function copyAccountValue(account: RemoteAccount, kind: 'username' | 'totp'): Promise<void> {
  const value = kind === 'username' ? account.loginUsername : codeForCopy(account.id)
  if (!value) {
    ElMessage.warning(kind === 'totp' ? '验证码不可用或已过期，请等待刷新。' : '该账号尚未配置登录账号。')
    return
  }
  try {
    await navigator.clipboard.writeText(value)
    ElMessage.success(kind === 'totp' ? 'TOTP 验证码已复制。' : '远端账号已复制。')
  } catch {
    ElMessage.error('浏览器未允许复制，请手动选择并复制。')
  }
}

interface AccountMarket {
  sourceId: string
  displayName: string
  baseUrl: string | null
  enabled: boolean
  accounts: RemoteAccount[]
}

const markets = computed<AccountMarket[]>(() => {
  const grouped = new Map<string, AccountMarket>()
  for (const source of [...sources.value].sort((a, b) => a.displayOrder - b.displayOrder || a.sourceId.localeCompare(b.sourceId))) {
    grouped.set(source.sourceId, {
      sourceId: source.sourceId, displayName: source.displayName,
      baseUrl: source.baseUrl, enabled: source.enabled, accounts: [],
    })
  }
  for (const account of accounts.value) {
    if (!grouped.has(account.sourceId)) {
      grouped.set(account.sourceId, {
        sourceId: account.sourceId, displayName: account.sourceDisplayName,
        baseUrl: account.sourceBaseUrl, enabled: account.sourceEnabled, accounts: [],
      })
    }
    grouped.get(account.sourceId)!.accounts.push(account)
  }
  for (const market of grouped.values()) {
    market.accounts.sort((a, b) => Number(b.isDefault) - Number(a.isDefault)
      || a.createdAt.localeCompare(b.createdAt) || a.id.localeCompare(b.id))
  }
  return [...grouped.values()]
})

function expandAll(expanded: boolean): void {
  for (const market of markets.value) expandedMarkets[market.sourceId] = expanded
}

function defaultAccountName(market: AccountMarket): string {
  const account = market.accounts.find(item => item.isDefault)
  return account ? account.loginUsername || account.displayName : '未设置'
}
const accountDialogVisible = ref(false)
const presetDialogVisible = ref(false)
const editingAccount = ref<RemoteAccount | null>(null)
const connectionBusy = reactive<Record<string, string>>({})
const claimReadBusy = reactive<Record<string, boolean>>({})
const redemptionDeleteBusy = reactive<Record<string, boolean>>({})
const policyAccount = ref<RemoteAccount | null>(null)
const policyVisible = ref(false)
const policySaving = ref(false)
const policyForm = reactive({ autoRelogin: true, periodic: false, intervalHours: 1 })
const clockNow = ref(Date.now())
let clockTimer: ReturnType<typeof setInterval> | undefined
const presetAccount = ref<RemoteAccount | null>(null)
const presetTags = ref<RemoteTag[]>([])
const presetTiers = ref<RewardTierPresetTier[]>([])
const accountForm = reactive({
  sourceId: '',
  loginUsername: '',
  displayName: '',
  password: '',
  totpSecret: '',
  enabled: true,
  isDefault: false,
})

const selectedSource = computed(
  () => sources.value.find((source) => source.sourceId === accountForm.sourceId) || null,
)
const isLegacyAccount = computed(
  () => editingAccount.value?.credentialMode === 'LEGACY_SOURCE',
)

async function load(): Promise<void> {
  loading.value = true
  loadError.value = ''
  try {
    const canManage = hasErpPermission('ERP_REMOTE_ACCOUNT_MANAGE')
    const [nextSources, nextAccounts] = await Promise.all([
      canManage ? fetchAllSources() : Promise.resolve([]),
      fetchRemoteAccounts(),
    ])
    sources.value = nextSources
    accounts.value = nextAccounts
    void refreshTotp()
    markets.value.forEach((market, index) => {
      if (!(market.sourceId in expandedMarkets)) expandedMarkets[market.sourceId] = index === 0
    })
  } catch (error) {
    loadError.value = apiErrorMessage(error, '远端账号加载失败。')
    ElMessage.error(loadError.value)
  } finally {
    loading.value = false
  }
}

async function setClaimRead(account: RemoteAccount, enabled: boolean): Promise<void> {
  claimReadBusy[account.id] = true
  try {
    const updated = await updateRemoteAccountCapabilities(account.id, {
      ERP_REDEMPTION_CLAIM_READ: enabled,
    })
    accounts.value = accounts.value.map(item => item.id === account.id ? updated : item)
    ElMessage.success(enabled ? '已授权读取兑换码领取记录' : '已停止读取兑换码领取记录')
  } catch (error) {
    ElMessage.error(apiErrorMessage(error, '领取记录读取授权保存失败。'))
  } finally { delete claimReadBusy[account.id] }
}

async function setRedemptionDelete(account: RemoteAccount, enabled: boolean): Promise<void> {
  if (!canManage.value || redemptionDeleteBusy[account.id]) return
  redemptionDeleteBusy[account.id] = true
  try {
    if (enabled) {
      try {
        await ElMessageBox.confirm(
          `为 ${account.sourceDisplayName} / ${account.loginUsername || account.displayName} 开启兑换码永久删除能力？开启后，具备兑换码操作权限的用户可在预检并确认范围后永久删除远端配置。此次只开通能力，不执行删除。`,
          '开启兑换码永久删除能力',
          { type: 'warning', confirmButtonText: '确认开启', cancelButtonText: '取消', closeOnClickModal: false },
        )
      } catch { return }
    }
    const updated = await updateRemoteAccountCapabilities(account.id, { ERP_REDEMPTION_DELETE: enabled })
    accounts.value = accounts.value.map(item => item.id === account.id ? updated : item)
    ElMessage.success(enabled ? '已开启兑换码永久删除能力，请返回任务重新预检并确认' : '已关闭兑换码永久删除能力')
  } catch (error) {
    ElMessage.error(apiErrorMessage(error, '兑换码删除能力授权保存失败。'))
  } finally { delete redemptionDeleteBusy[account.id] }
}

function resetAccountForm(): void {
  editingAccount.value = null
  accountForm.sourceId = ''
  accountForm.loginUsername = ''
  accountForm.displayName = ''
  accountForm.password = ''
  accountForm.totpSecret = ''
  accountForm.enabled = true
  accountForm.isDefault = false
}

function coolingDown(account: RemoteAccount): boolean {
  return Boolean(account.loginRetryAfter && new Date(account.loginRetryAfter).getTime() > clockNow.value)
}

function sessionLabel(account: RemoteAccount): string {
  if (!account.enabled || !account.sourceEnabled) return '已停用'
  if (coolingDown(account)) return '登录冷却中'
  if (account.hasActiveSession && account.sessionExpiresAt
      && new Date(account.sessionExpiresAt).getTime() > clockNow.value) return '会话可用'
  if (account.sessionLastError) return '连接异常'
  return account.lastLoggedInAt ? '会话已过期' : '尚未连接'
}

async function runConnection(account: RemoteAccount, operation: 'CHECK' | 'RELOGIN'): Promise<void> {
  if (connectionBusy[account.id] || coolingDown(account)) return
  try {
    await ElMessageBox.confirm(
      operation === 'CHECK'
        ? '将访问远端检查兑换码配置读取权限；会话不可用时按自动重登设置登录，不会创建或发布兑换码。'
        : '将重新登录远端并更新统一会话，可能使旧会话失效。不会重试失败的兑换码任务。',
      operation === 'CHECK' ? '检测连接' : '重新登录',
      { confirmButtonText: '确认执行', cancelButtonText: '取消', type: 'warning' },
    )
  } catch { return }
  connectionBusy[account.id] = operation
  try {
    await operateAccountConnection(account.id, operation)
    ElMessage.success(operation === 'CHECK' ? '连接正常，已验证配置读取权限。' : '重新登录成功，会话已更新。')
  } catch (error) {
    ElMessage.error(apiErrorMessage(error, '远端连接操作失败。'))
  } finally {
    delete connectionBusy[account.id]
    await load()
  }
}

function openSessionPolicy(account: RemoteAccount): void {
  policyAccount.value = account
  policyForm.autoRelogin = account.autoRelogin
  policyForm.periodic = account.reloginIntervalHours !== null
  policyForm.intervalHours = Math.max(1, Math.ceil(account.reloginIntervalHours || 1))
  policyVisible.value = true
}

async function saveSessionPolicy(): Promise<void> {
  if (!policyAccount.value) return
  if (policyForm.periodic && (!Number.isInteger(policyForm.intervalHours)
      || policyForm.intervalHours < 1 || policyForm.intervalHours > 168)) {
    ElMessage.warning('重登间隔必须为 1～168 小时的整数。')
    return
  }
  policySaving.value = true
  try {
    await saveAccountSessionPolicy(policyAccount.value.id, {
      autoRelogin: policyForm.autoRelogin,
      reloginIntervalHours: policyForm.periodic ? policyForm.intervalHours : null,
      executionConfirmed: policyForm.periodic,
    })
    policyVisible.value = false
    ElMessage.success('登录设置已保存；本次保存不会立即连接远端。')
    await load()
  } catch (error) {
    ElMessage.error(apiErrorMessage(error, '登录设置保存失败。'))
  } finally { policySaving.value = false }
}

function openCreateAccount(sourceId?: string): void {
  if (!sources.value.length) {
    ElMessage.warning('请先创建盘口，再为盘口配置远端账号。')
    void router.push('/settings/sources')
    return
  }
  resetAccountForm()
  const requestedSourceId = sourceId || String(route.query.sourceId || '')
  accountForm.sourceId = sources.value.some((source) => source.sourceId === requestedSourceId)
    ? requestedSourceId
    : sources.value[0]?.sourceId || ''
  accountForm.isDefault = !accounts.value.some(
    (account) => account.sourceId === accountForm.sourceId && account.isDefault,
  )
  accountDialogVisible.value = true
}

function openEditAccount(account: RemoteAccount): void {
  editingAccount.value = account
  accountForm.sourceId = account.sourceId
  accountForm.loginUsername = account.loginUsername || ''
  accountForm.displayName = account.displayName
  accountForm.password = ''
  accountForm.totpSecret = ''
  accountForm.enabled = account.enabled
  accountForm.isDefault = account.isDefault
  accountDialogVisible.value = true
}

function selectSource(sourceId: string): void {
  if (editingAccount.value) return
  accountForm.isDefault = !accounts.value.some(
    (account) => account.sourceId === sourceId && account.isDefault,
  )
}

function validateAccount(): boolean {
  if (!accountForm.displayName.trim()) {
    ElMessage.warning('请填写远端账号显示名称。')
    return false
  }
  if (!accountForm.sourceId || !accountForm.loginUsername.trim()) {
    ElMessage.warning('请选择所属盘口，并填写远端登录账号。')
    return false
  }
  if (
    (!editingAccount.value || isLegacyAccount.value) &&
    (!accountForm.password || !accountForm.totpSecret.trim())
  ) {
    ElMessage.warning('请同时填写密码和 TOTP Secret。')
    return false
  }
  return true
}

async function saveAccount(): Promise<void> {
  if (!validateAccount()) return
  saving.value = true
  try {
    if (editingAccount.value) {
      const payload: {
        displayName?: string
        enabled?: boolean
        isDefault?: boolean
        loginUsername?: string
        credentials?: { password?: string; totpSecret?: string }
      } = {
        displayName: accountForm.displayName.trim(),
        enabled: accountForm.enabled,
      }
      if (accountForm.loginUsername.trim()) {
        payload.loginUsername = accountForm.loginUsername.trim()
      }
      if (accountForm.password || accountForm.totpSecret.trim()) {
        payload.credentials = {
          password: accountForm.password || undefined,
          totpSecret: accountForm.totpSecret.trim() || undefined,
        }
      }
      if (accountForm.isDefault && !editingAccount.value.isDefault) {
        payload.isDefault = true
      }
      await updateRemoteAccount(editingAccount.value.id, payload)
      ElMessage.success('远端账号已更新。')
    } else {
      await createRemoteAccount({
        sourceId: accountForm.sourceId,
        loginUsername: accountForm.loginUsername.trim(),
        displayName: accountForm.displayName.trim(),
        enabled: accountForm.enabled,
        isDefault: accountForm.isDefault,
        credentials: {
          password: accountForm.password,
          totpSecret: accountForm.totpSecret.trim(),
        },
      })
      ElMessage.success('远端账号已创建。领取统计读取需单独授权；需要时请在盘口配置中启用盘口。')
    }
    accountDialogVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(apiErrorMessage(error, '远端账号保存失败。'))
  } finally {
    saving.value = false
  }
}

async function removeLegacyAccount(account: RemoteAccount): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认删除 ${account.sourceDisplayName} 的“${account.displayName}”吗？系统会先校验当前默认账号、全部功能及标签/档位配置。`,
      '删除历史账号',
      {
        type: 'warning',
        confirmButtonText: '确认删除',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  saving.value = true
  try {
    await deleteLegacyRemoteAccount(account.id)
    ElMessage.success('历史账号已删除，当前默认账号继续承担分析与 ERP 功能。')
    await load()
  } catch (error) {
    ElMessage.error(apiErrorMessage(error, '历史账号删除失败。'))
  } finally {
    saving.value = false
  }
}

async function openPreset(account: RemoteAccount): Promise<void> {
  saving.value = true
  try {
    const [snapshot, preset] = await Promise.all([
      fetchRemoteTagSnapshot(account.id),
      fetchRewardTierPreset(account.id),
    ])
    presetAccount.value = account
    presetTags.value = snapshot.tags.map((tag) => ({ ...tag }))
    presetTiers.value = preset.tiers.map((tier) => ({ ...tier, labelIds: [...tier.labelIds] }))
    presetDialogVisible.value = true
  } catch (error) {
    ElMessage.error(apiErrorMessage(error, '标签与兑换档位加载失败。'))
  } finally {
    saving.value = false
  }
}

function addTag(): void {
  presetTags.value.push({ id: 1, name: '' })
}

function addTier(): void {
  presetTiers.value.push({
    labelIds: [],
    displayName: '',
    minDepositAmount: '0',
    bonusAmount: '0',
    bonusMaxAmount: '0',
  })
}

async function savePreset(): Promise<void> {
  if (!presetAccount.value) return
  const tags = presetTags.value.filter((tag) => tag.id > 0 && tag.name.trim())
  if (!tags.length || !presetTiers.value.length) {
    ElMessage.warning('至少配置一个标签和一个兑换档位。')
    return
  }
  saving.value = true
  try {
    await saveRemoteTagSnapshot(presetAccount.value.id, tags)
    await saveRewardTierPreset(presetAccount.value.id, presetTiers.value, tags)
    ElMessage.success('标签快照与兑换档位已保存。')
    presetDialogVisible.value = false
  } catch (error) {
    ElMessage.error(apiErrorMessage(error, '标签与兑换档位保存失败。'))
  } finally {
    saving.value = false
  }
}

onMounted(async () => {
  clockTimer = setInterval(() => { clockNow.value = Date.now() }, 1000)
  await load()
  if (route.query.create === '1' && hasErpPermission('ERP_REMOTE_ACCOUNT_MANAGE')) {
    openCreateAccount()
  }
})
onUnmounted(() => { if (clockTimer) clearInterval(clockTimer) })
</script>

<template>
  <div class="page-stack remote-accounts-page">
    <header class="page-header">
      <div>
        <span class="page-eyebrow">Unified remote accounts</span>
        <h1>盘口与远端账号</h1>
        <p>按盘口管理默认与备用账号，分别查看登录会话和领取记录读取授权。</p>
      </div>
      <div class="header-actions">
        <el-button :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
        <el-button v-if="hasErpPermission('ERP_REMOTE_ACCOUNT_MANAGE')" @click="router.push('/settings/sources')">管理盘口</el-button>
        <el-button v-if="hasErpPermission('ERP_REMOTE_ACCOUNT_MANAGE')" type="primary" :icon="Plus" @click="openCreateAccount()">新建账号</el-button>
      </div>
    </header>

    <el-alert
      title="配置顺序：先配置盘口，再创建账号"
      description="每个盘口使用独立账号。领取同步优先使用任务绑定账号，读取失败时可切换同盘口已授权的备用账号；领取统计读取需单独授权，会话可用不代表远端权限已通过校验。"
      type="info"
      show-icon
      :closable="false"
    />

    <el-alert v-if="loadError" :title="loadError" type="error" show-icon :closable="false" />

    <section v-loading="loading && markets.length > 0" class="market-directory" aria-label="盘口与归属账号" :aria-busy="loading">
      <div v-if="markets.length" class="directory-toolbar">
        <span>{{ markets.length }} 个盘口 · {{ accounts.length }} 个账号</span>
        <div class="directory-actions"><el-button text @click="expandAll(true)">展开全部</el-button><el-button text @click="expandAll(false)">收起全部</el-button></div>
      </div>
      <el-skeleton v-if="loading && !markets.length" :rows="6" animated class="surface-card directory-loading" />
      <el-empty v-else-if="!markets.length && !loadError" :description="canManage ? '尚未配置盘口，请先创建盘口再添加账号' : '暂无可查看的远端账号'" />
      <article v-for="market in markets" :key="market.sourceId" class="surface-card market-card" :aria-labelledby="`market-title-${market.sourceId}`">
        <header class="market-heading">
          <div class="market-identity">
            <span class="market-eyebrow">盘口 · {{ market.sourceId }}</span>
            <div class="market-title"><h2 :id="`market-title-${market.sourceId}`">{{ market.displayName }}</h2><el-tag :type="market.enabled ? 'success' : 'info'" effect="plain">{{ market.enabled ? '盘口已启用' : '盘口已停用' }}</el-tag></div>
          </div>
          <el-button v-if="canManage" :icon="Plus" @click="openCreateAccount(market.sourceId)">添加账号</el-button>
        </header>
        <div class="market-metadata">
          <div class="market-address"><span class="metadata-label">后台地址</span><span class="address-value" :title="market.baseUrl || undefined">{{ market.baseUrl || '尚未配置后台地址' }}</span></div>
          <div class="market-default"><span class="metadata-label">默认账号</span><strong>{{ defaultAccountName(market) }}</strong></div>
        </div>
        <div class="market-accounts-heading">
          <div><h3>归属账号</h3><span>{{ market.accounts.length }} 个账号 · {{ market.accounts.filter(account => account.enabled).length }} 个启用</span></div>
          <el-button
            :icon="expandedMarkets[market.sourceId] ? ArrowUp : ArrowDown"
            :aria-expanded="Boolean(expandedMarkets[market.sourceId])"
            :aria-controls="`market-accounts-${market.sourceId}`"
            :aria-label="`${expandedMarkets[market.sourceId] ? '收起' : '展开'} ${market.displayName} 的账号`"
            @click="expandedMarkets[market.sourceId] = !expandedMarkets[market.sourceId]"
          >{{ expandedMarkets[market.sourceId] ? '收起账号' : `展开账号（${market.accounts.length}）` }}</el-button>
        </div>
        <div v-show="expandedMarkets[market.sourceId]" :id="`market-accounts-${market.sourceId}`" class="market-accounts">
          <el-empty v-if="!market.accounts.length" description="该盘口尚未添加账号" :image-size="64"><el-button v-if="canManage" type="primary" :icon="Plus" @click="openCreateAccount(market.sourceId)">添加首个账号</el-button></el-empty>
          <RemoteAccountCard
            v-for="account in market.accounts" :key="account.id"
            :account="account" :can-manage="canManage" :session-state="sessionLabel(account)"
            :cooling-down="coolingDown(account)" :busy-operation="connectionBusy[account.id]"
            :read-busy="claimReadBusy[account.id]" :saving="saving"
            :delete-busy="redemptionDeleteBusy[account.id]"
            :enabled-busy="enabledBusy[account.id]"
            :default-busy="defaultBusy[account.sourceId]"
            :totp-item="totpItems[account.id]" :totp-remaining="totpRemaining"
            :totp-loading="totpLoading" :totp-error="totpError"
            @check="runConnection(account, 'CHECK')" @relogin="runConnection(account, 'RELOGIN')"
            @edit="openEditAccount(account)" @policy="openSessionPolicy(account)"
            @preset="openPreset(account)" @remove="removeLegacyAccount(account)"
            @claim-read="setClaimRead(account, $event)"
            @redemption-delete="setRedemptionDelete(account, $event)"
            @copy-username="copyAccountValue(account, 'username')"
            @copy-totp="copyAccountValue(account, 'totp')"
            @enabled="setAccountEnabled(account, $event)"
            @default-account="setDefaultAccount(account, $event)"
          />
        </div>
      </article>
    </section>

    <el-dialog v-model="policyVisible" title="自动登录设置" width="min(580px, calc(100vw - 32px))">
      <p v-if="policyAccount">{{ policyAccount.sourceDisplayName }} · {{ policyAccount.loginUsername }}</p>
      <el-form label-position="top" class="session-policy-form">
        <el-form-item label="会话过期后自动重新登录">
          <el-switch v-model="policyForm.autoRelogin" />
          <span class="field-help">业务请求发现会话过期时重新登录；明确的登录失效响应最多重登并重试一次。关闭后需手动重新登录。</span>
        </el-form-item>
        <el-form-item label="按指定时间间隔重新登录">
          <el-switch v-model="policyForm.periodic" />
          <span class="field-help">由后台执行，关闭页面仍生效。默认关闭；开启会增加远端登录次数。</span>
        </el-form-item>
        <el-form-item v-if="policyForm.periodic" label="重登间隔（小时）">
          <el-input-number v-model="policyForm.intervalHours" :min="1" :max="168" :precision="0" />
          <span class="field-help">1～168 小时。首次在保存间隔后执行；此后从最近成功登录计算。登录失败会进入冷却。</span>
        </el-form-item>
        <el-alert :closable="false" type="warning" show-icon
          title="登录限流保护"
          :description="policyForm.periodic ? '保存即授权后台按此间隔登录该账号。重新登录可能使旧会话失效；冷却期内不会强行重登。不会自动补跑兑换码任务。' : '检测连接会优先复用已有会话；手动重登仍受冷却保护。保存设置不会立即登录远端。'" />
      </el-form>
      <template #footer>
        <el-button @click="policyVisible = false">取消</el-button>
        <el-button type="primary" :loading="policySaving" @click="saveSessionPolicy">{{ policyForm.periodic ? '保存并启用定时登录' : '保存设置' }}</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="accountDialogVisible"
      :title="editingAccount ? '编辑远端账号' : '新建远端账号'"
      width="min(620px, calc(100vw - 32px))"
    >
      <el-form label-position="top">
        <el-alert
          v-if="isLegacyAccount"
          title="请重新配置这个历史账号"
          description="填写登录账号、密码和 TOTP Secret 后，分析与 ERP 会统一使用这条账号记录；旧盘口凭据不再参与账号选择。"
          type="warning"
          show-icon
          :closable="false"
        />
        <el-form-item label="所属盘口">
          <el-select
            v-model="accountForm.sourceId"
            :disabled="Boolean(editingAccount)"
            style="width: 100%"
            @change="selectSource"
          >
            <el-option
              v-for="source in sources"
              :key="source.sourceId"
              :label="`${source.displayName} · ${source.sourceId}`"
              :value="source.sourceId"
            />
          </el-select>
          <span v-if="selectedSource" class="field-help">
            {{ selectedSource.baseUrl || '该盘口尚未配置 Base URL' }}
          </span>
        </el-form-item>
        <div class="form-grid">
          <el-form-item label="远端登录账号">
            <el-input v-model="accountForm.loginUsername" autocomplete="username" />
          </el-form-item>
          <el-form-item label="账号显示名称">
            <el-input v-model="accountForm.displayName" placeholder="例如 RajWin 主账号" />
          </el-form-item>
        </div>
        <div class="form-grid">
          <el-form-item :label="editingAccount && !isLegacyAccount ? '登录密码（留空不修改）' : '登录密码'">
            <el-input
              v-model="accountForm.password"
              type="password"
              show-password
              autocomplete="new-password"
            />
          </el-form-item>
          <el-form-item :label="editingAccount && !isLegacyAccount ? 'TOTP Secret（留空不修改）' : 'TOTP Secret'">
            <el-input
              v-model="accountForm.totpSecret"
              type="password"
              show-password
              autocomplete="off"
            />
          </el-form-item>
        </div>
        <div class="form-grid">
          <el-form-item label="启用账号">
            <el-switch
              v-model="accountForm.enabled"
              :disabled="Boolean(editingAccount?.isDefault)"
            />
            <span v-if="editingAccount?.isDefault" class="field-help">
              默认账号不能直接停用，请先将其他账号设为默认。
            </span>
          </el-form-item>
          <el-form-item label="默认账号">
            <el-switch
              v-model="accountForm.isDefault"
              :disabled="Boolean(editingAccount?.isDefault)"
            />
            <span class="field-help">默认账号作为后台任务的优先账号；领取同步失败时可尝试同盘口已授权的备用账号。</span>
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="accountDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveAccount">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="presetDialogVisible" title="标签快照与兑换档位" width="min(920px, calc(100vw - 32px))">
      <el-alert
        title="当前仅保存本地配置"
        description="这里用于迁移或人工维护标签目录与档位预设；不会连接盘口或同步标签。获得单独授权后，远端同步可替换本地快照。"
        type="warning"
        show-icon
        :closable="false"
      />
      <div class="preset-heading"><strong>标签快照</strong><el-button size="small" @click="addTag">添加标签</el-button></div>
      <div class="tag-editor">
        <div v-for="(tag, index) in presetTags" :key="index" class="tag-editor__row">
          <el-input-number v-model="tag.id" :min="1" controls-position="right" />
          <el-input v-model="tag.name" placeholder="标签名称" />
          <el-button type="danger" link @click="presetTags.splice(index, 1)">删除</el-button>
        </div>
      </div>
      <div class="preset-heading"><strong>兑换金额档位</strong><el-button size="small" @click="addTier">添加档位</el-button></div>
      <el-table :data="presetTiers" row-key="displayName" max-height="340">
        <el-table-column label="显示名称" min-width="150"><template #default="{ row }"><el-input v-model="row.displayName" /></template></el-table-column>
        <el-table-column label="标签" min-width="210"><template #default="{ row }"><el-select v-model="row.labelIds" multiple filterable><el-option v-for="tag in presetTags" :key="tag.id" :label="`${tag.name} (${tag.id})`" :value="tag.id" /></el-select></template></el-table-column>
        <el-table-column label="充值门槛" width="130"><template #default="{ row }"><el-input v-model="row.minDepositAmount" /></template></el-table-column>
        <el-table-column label="兑换金额" width="130"><template #default="{ row }"><el-input v-model="row.bonusAmount" /></template></el-table-column>
        <el-table-column label="最大奖金" width="130"><template #default="{ row }"><el-input v-model="row.bonusMaxAmount" /></template></el-table-column>
        <el-table-column label="操作" width="70"><template #default="{ $index }"><el-button type="danger" link @click="presetTiers.splice($index, 1)">删除</el-button></template></el-table-column>
      </el-table>
      <template #footer><el-button @click="presetDialogVisible = false">取消</el-button><el-button type="primary" :loading="saving" @click="savePreset">保存配置</el-button></template>
    </el-dialog>
  </div>
</template>

<style scoped>
.remote-accounts-page { min-width: 0; }
.remote-accounts-page .header-actions { flex-wrap: wrap; }
.market-directory { display: grid; gap: 16px; min-width: 0; }
.directory-toolbar, .market-heading, .market-accounts-heading { display: flex; justify-content: space-between; align-items: center; gap: 16px; }
.directory-toolbar { color: var(--ink-muted); font-size: 13px; flex-wrap: wrap; }
.directory-actions { display: flex; gap: 4px; }
.directory-actions .el-button { margin-left: 0; }
.directory-loading { padding: 24px; }
.market-card { min-width: 0; padding: 20px; box-shadow: none; }
.market-heading { flex-wrap: wrap; }
.market-identity { min-width: 0; }
.market-eyebrow { color: var(--ink-muted); font-size: 11px; font-weight: 600; letter-spacing: .06em; overflow-wrap: anywhere; }
.market-title { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; margin-top: 4px; }
.market-title h2 { color: var(--ink-strong); margin: 0; font-size: 22px; font-weight: 650; line-height: 1.4; overflow-wrap: anywhere; }
.market-metadata { display: grid; grid-template-columns: minmax(0, 1fr) minmax(160px, .3fr); gap: 16px; margin: 16px 0 20px; }
.market-address, .market-default { display: grid; gap: 4px; min-width: 0; font-size: 13px; }
.metadata-label { font-size: 12px; color: var(--ink-muted); }
.address-value { color: var(--ink); overflow-wrap: anywhere; line-height: 1.6; }
.market-default strong { color: var(--ink-strong); font-weight: 500; overflow-wrap: anywhere; }
.market-accounts-heading { border-top: 1px solid var(--border); padding-top: 16px; flex-wrap: wrap; }
.market-accounts-heading h3 { color: var(--ink-strong); font-size: 14px; margin: 0 0 4px; }
.market-accounts-heading span { color: var(--ink-muted); font-size: 12px; }
.market-accounts { display: grid; gap: 12px; margin-top: 16px; }
.field-help { display: block; margin-top: 4px; color: var(--ink-muted); font-size: 12px; }
.session-policy-form .field-help { width: 100%; line-height: 1.6; }
.preset-heading { display: flex; align-items: center; justify-content: space-between; margin: 18px 0 10px; }
.tag-editor { display: grid; gap: 8px; }
.tag-editor__row { display: grid; grid-template-columns: 160px 1fr 60px; gap: 10px; align-items: center; }
@media (max-width: 640px) {
  .market-card { padding: 16px; }
  .market-metadata { grid-template-columns: minmax(0, 1fr); }
  .market-title h2 { font-size: 20px; }
  .remote-accounts-page :deep(.el-dialog__body) { overflow-x: auto; }
  .tag-editor__row { grid-template-columns: 100px minmax(100px, 1fr) 48px; }
}
</style>
