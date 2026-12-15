<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import { api } from '@/api/client'
import type { RedemptionTaskDeletionView } from '@/api/types'

const props = defineProps<{ taskId: string | number; taskNumber: string; issueIds?: Array<string | number>; startNew?: boolean; embedded?: boolean; readOnlyOpen?: boolean }>()
const emit = defineEmits<{ close: []; changed: [] }>()
const plan = ref<RedemptionTaskDeletionView>()
const working = ref(false)
const error = ref('')
const enteredTaskNumber = ref('')
const acknowledged = ref(false)
const sharedDecisionOpen = ref(false)
const selectedSharedIds = ref<Array<string | number>>([])
let closed = false
onUnmounted(() => { closed = true })
function sharedWithOtherTask(item: RedemptionTaskDeletionView['items'][number]) { return item.sharedTasks.some(task => task !== props.taskNumber) }
const pageSize = 50
const currentPage = ref(1)
const sharedPage = ref(1)
const pageLoading = ref(false)
const sharedRows = ref<RedemptionTaskDeletionView['items']>([])
type Item = RedemptionTaskDeletionView['items'][number]
let pageChanges: Map<string, Item> | undefined

// Older servers return one unpaged array. Never hand that array to el-table.
const entries = computed(() => plan.value?.items.filter(item => item.status !== 'SKIPPED') || [])
const visibleRows = computed(() => plan.value?.counts ? plan.value.items :
  entries.value.slice((currentPage.value - 1) * pageSize, currentPage.value * pageSize))
const counts = computed(() => plan.value?.counts)
const readyCount = computed(() => counts.value?.ready ?? entries.value.filter(item => item.status === 'CHECKED' && (plan.value?.sharedReview || !sharedWithOtherTask(item))).length)
const sharedSkippedItems = computed(() => counts.value ? sharedRows.value :
  entries.value.filter(item => item.status === 'SHARED_SKIPPED' || item.status === 'CHECKED' && !plan.value?.sharedReview && sharedWithOtherTask(item)))
const sharedVisible = computed(() => counts.value ? sharedSkippedItems.value :
  sharedSkippedItems.value.slice((sharedPage.value - 1) * pageSize, sharedPage.value * pageSize))
const sharedSkippedCount = computed(() => counts.value?.shared ?? sharedSkippedItems.value.length)
const canChooseShared = computed(() => plan.value && !plan.value.scopeChanged && !plan.value.busy
  && ['CHECKED', 'PAUSED', 'FINISHED'].includes(plan.value.status) && !readyCount.value && !working.value && !pageLoading.value)
const presentCount = computed(() => counts.value?.present ?? entries.value.filter(item => item.status !== 'DELETED' && item.plan?.observation?.state === 'PRESENT').length)
const unexecutedCount = computed(() => counts.value?.unexecuted ?? entries.value.filter(item => ['WAITING', 'CHECKED', 'BLOCKED', 'SHARED_SKIPPED'].includes(item.status)).length)
const excludedCount = computed(() => totalCount.value - readyCount.value)
const keptCount = computed(() => counts.value?.kept ?? entries.value.filter(item => item.status === 'KEPT').length)
const deletedCount = computed(() => counts.value?.deleted ?? entries.value.filter(item => item.status === 'DELETED').length)
const blockedCount = computed(() => counts.value?.blocked ?? entries.value.filter(item => item.status === 'BLOCKED').length)
const unknownCount = computed(() => counts.value?.unknown ?? entries.value.filter(item => item.status === 'UNKNOWN').length)
const checkedCount = computed(() => counts.value?.checked ?? entries.value.filter(item => item.status !== 'WAITING').length)
const totalCount = computed(() => counts.value?.total ?? entries.value.length)
const skippedCount = computed(() => counts.value?.skipped ?? (plan.value?.items.filter(item => item.status === 'SKIPPED').length || 0))
const executionStage = computed(() => Boolean(plan.value && (['RUNNING', 'PAUSED', 'FINISHED'].includes(plan.value.status) || unknownCount.value)))
const stageTitle = computed(() => {
  if (!plan.value) return props.readOnlyOpen && !props.startNew ? '暂无删除进度' : '正在准备删除前预检'
  if (plan.value.scopeChanged) return '配置范围已变化，旧预检不能用于删除'
  if (!totalCount.value) return '本次没有已登记有效配置 ID 的记录，无需删除'
  if (plan.value.status === 'CHECKING') return `删除前预检中（${checkedCount.value}/${totalCount.value}），尚未开始删除`
  if (plan.value.status === 'CHECKED') {
    if (readyCount.value) return '预检结束，等待你确认删除'
    if (sharedSkippedCount.value) return '预检结束，共享配置已默认跳过'
    return deletedCount.value ? '预检结束，本轮没有可继续删除的配置' : '预检未通过，尚未开始删除'
  }
  if (plan.value.status === 'RUNNING') return working.value || plan.value.busy ? '正在执行已确认的删除' : '删除已确认，等待继续处理'
  if (plan.value.status === 'PAUSED') return '删除已暂停，请先核对结果'
  if (plan.value.status === 'FINISHED') return sharedSkippedCount.value ? '本轮处理结束，共享配置未删除' : deletedCount.value === totalCount.value ? '全部配置已确认删除或不存在' : '本轮可执行项已处理，其他项未删除'
  return '本轮预检已结束，请重新预检'
})
const progressPercent = computed(() => {
  if (!totalCount.value) return 0
  const checking = plan.value?.status === 'CHECKING'
  if (plan.value?.status === 'CHECKED' && !plan.value.scopeChanged) return 100
  const done = checking ? checkedCount.value : deletedCount.value
  return Math.min(checking || done < totalCount.value ? 99 : 100, Math.floor(done * 100 / totalCount.value))
})
const permissionBlocked = computed(() => counts.value?.permissionBlocked ?? entries.value.some(item => item.status === 'BLOCKED' && item.message?.includes('兑换码永久删除')))
const otherTasks = computed(() => counts.value?.otherTasks ?? [...new Set(entries.value.flatMap(item => item.sharedTasks))].filter(id => id !== props.taskNumber))
const canConfirm = computed(() => plan.value?.status === 'CHECKED' && !plan.value.busy && !plan.value.scopeChanged
  && readyCount.value > 0 && acknowledged.value && enteredTaskNumber.value.trim() === props.taskNumber && !working.value && !pageLoading.value)

function replacePlan(value: RedemptionTaskDeletionView) {
  pageChanges = undefined
  pageLoading.value = false
  currentPage.value = 1
  sharedPage.value = 1
  selectedSharedIds.value = []
  sharedDecisionOpen.value = false
  sharedRows.value = []
  acknowledged.value = false
  enteredTaskNumber.value = ''
  plan.value = value
}

async function loadPage(page: number, shared = false) {
  const current = plan.value
  if (!current || pageLoading.value || closed) return
  if (shared) selectedSharedIds.value = []
  if (!current.counts) {
    if (shared) sharedPage.value = page
    else currentPage.value = page
    return
  }
  const changes = new Map<string, Item>()
  pageChanges = changes
  pageLoading.value = true
  try {
    const data = await api.redemption.taskDeletion(current.taskId, current.id, page, shared)
    if (closed || pageChanges !== changes || plan.value !== current) return
    if (data.id !== current.id || data.scopeChanged || (!working.value && data.rowVersion !== current.rowVersion)) {
      if (data.scopeChanged) current.scopeChanged = true
      acknowledged.value = false
      enteredTaskNumber.value = ''
      error.value = '预检记录已变化，请刷新进度后重新核对。'
      return
    }
    if (shared) {
      sharedRows.value = data.items
      sharedPage.value = page
    } else {
      // The sequential preflight may have advanced while this page was in flight.
      current.items = data.items.map(item => changes.get(String(item.issueId)) || item)
      currentPage.value = page
    }
  } catch (failure) {
    if (pageChanges === changes) error.value = failure instanceof Error ? failure.message : '读取明细失败，请重试'
  } finally {
    if (pageChanges === changes) {
      pageChanges = undefined
      pageLoading.value = false
    }
  }
}

function applyStep(current: RedemptionTaskDeletionView, update: RedemptionTaskDeletionView) {
  if (current.id !== update.id || current.taskId !== update.taskId) throw new Error('预检记录已变化，请刷新进度')
  if (!update.counts) { plan.value = update; return }
  for (const item of update.items) {
    pageChanges?.set(String(item.issueId), item)
    const index = current.items.findIndex(row => String(row.issueId) === String(item.issueId))
    if (index >= 0) current.items[index] = item
  }
  current.rowVersion = update.rowVersion
  current.counts = update.counts
  current.status = update.status
  current.busy = update.busy
  current.scopeChanged = current.scopeChanged || update.scopeChanged
}

async function restartPreview() {
  const current = plan.value
  if (!current?.scopeChanged || current.busy || working.value || pageLoading.value) return
  await run(async () => {
    replacePlan(await api.redemption.restartTaskDeletionPreview(current))
    if (plan.value?.status === 'CHECKING') await advance()
  })
}

function statusLabel(status: string) {
  return ({ WAITING: '等待核验', CHECKED: '未执行 · 预检通过', SHARED_SKIPPED: '共享配置 · 默认不删除', SKIPPED: '未创建配置', BLOCKED: '检查未通过，未删除', UNKNOWN: '请求已提交或可能已提交 · 暂不重发', KEPT: '已核验并明确保留', DELETED: '已删除 / 已不存在' } as Record<string, string>)[status] || status
}
function existenceLabel(item: RedemptionTaskDeletionView['items'][number]) {
  if (item.status === 'DELETED') return '已确认不存在'
  return ({ PRESENT: '仍存在（上次核对）', ABSENT: '已确认不存在', IDENTITY_CHANGED: '身份或参数变化', UNAVAILABLE: '本次无法确认' } as Record<string, string>)[item.plan?.observation?.state || ''] || '尚未核对'
}
function checkedTime(value?: string) {
  if (!value) return '—'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? '—' : date.toLocaleString()
}
async function prepareRemaining() {
  if (!plan.value || working.value || plan.value.scopeChanged) return
  acknowledged.value = false
  enteredTaskNumber.value = ''
  selectedSharedIds.value = []
  sharedDecisionOpen.value = false
  await run(async () => {
    // Reconcile is read-only, including a lost response. No DELETE is sent by this action.
    replacePlan(await api.redemption.reconcileTaskDeletion(plan.value!))
    if (closed) return
    replacePlan(await api.redemption.previewTaskDeletion(props.taskId, undefined, plan.value!.id))
    if (plan.value?.status === 'CHECKING') await advance()
  })
}
function updateSharedSelection(items: RedemptionTaskDeletionView['items']) {
  const allowed = new Set(sharedVisible.value.map(item => String(item.issueId)))
  selectedSharedIds.value = items.filter(item => allowed.has(String(item.issueId))).map(item => item.issueId)
}
function toggleSharedDecision() {
  sharedDecisionOpen.value = !sharedDecisionOpen.value
  selectedSharedIds.value = []
  if (sharedDecisionOpen.value) void loadPage(1, true)
}
async function prepareSelectedShared() {
  if (!plan.value || !canChooseShared.value || !selectedSharedIds.value.length) return
  const ids = [...selectedSharedIds.value]
  await run(async () => {
    replacePlan(await api.redemption.previewSharedTaskDeletion(plan.value!, ids))
    if (plan.value?.status === 'CHECKING') await advance()
  })
}
async function advance() {
  const phase = plan.value?.status
  if (phase !== 'CHECKING' && phase !== 'RUNNING') return
  while (!closed && plan.value && !plan.value.scopeChanged && !plan.value.busy
      && plan.value.status === phase) {
    const current = plan.value
    const update = await api.redemption.nextTaskDeletion(current)
    if (closed || current !== plan.value) break
    applyStep(current, update)
  }
}
async function run(action: () => Promise<void>) {
  if (working.value || pageLoading.value || closed) return
  working.value = true
  error.value = ''
  try { await action() }
  catch (failure) { error.value = failure instanceof Error ? failure.message : '请求未完成，请刷新进度或核对结果；不要重复提交删除' }
  finally {
    working.value = false
    // Merely opening a preflight or browsing it does not require reloading the parent task list.
    if (executionStage.value || deletedCount.value || keptCount.value) emit('changed')
  }
}
async function confirm() {
  if (!canConfirm.value || !plan.value) return
  await run(async () => {
    replacePlan(await api.redemption.confirmTaskDeletion(plan.value!, enteredTaskNumber.value.trim()))
    await advance()
  })
}
async function refresh() {
  if (!plan.value) return
  await run(async () => { replacePlan(await api.redemption.taskDeletion(props.taskId, plan.value!.id)) })
}
async function reconcile() {
  if (!plan.value) return
  await run(async () => { replacePlan(await api.redemption.reconcileTaskDeletion(plan.value!)) })
}
async function keepConfiguration(issueId: string | number, sharedTasks: string[]) {
  await run(async () => {
    const checked = await api.redemption.previewDeletionKeep(issueId)
    if (checked.status !== 'KEPT') {
      try {
        await ElMessageBox.prompt(`已核验原配置 ${checked.configurationId} 仍存在，且与旧删除确认指纹一致。请确认旧删除请求已结束，并决定保留配置及库存，恢复相关业务。共享任务：${sharedTasks.join('、')}。原未知删除记录保留，旧删除不会重放。请输入配置 ID 确认。`, '确认保留原配置', {
          inputValidator: value => value.trim() === checked.configurationId || '请输入本次配置 ID', confirmButtonText: '确认保留并恢复业务', cancelButtonText: '取消', type: 'warning',
        })
      } catch { return }
      await api.redemption.confirmDeletionKeep(issueId, checked)
    }
    if (plan.value) replacePlan(await api.redemption.reconcileTaskDeletion(plan.value))
  })
}
async function resume() { await run(advance) }
onMounted(async () => {
  await run(async () => {
    if (props.startNew) {
      replacePlan(await api.redemption.previewTaskDeletion(props.taskId, props.issueIds))
      if (plan.value?.status === 'CHECKING') await advance()
      return
    }
    const latest = await api.redemption.latestTaskDeletion(props.taskId)
    if (latest) {
      replacePlan(latest)
      if (!props.readOnlyOpen && latest.status === 'CHECKING' && !latest.busy && !latest.scopeChanged) await advance()
    }
    else if (!props.readOnlyOpen) { replacePlan(await api.redemption.previewTaskDeletion(props.taskId)); await advance() }

  })
})
</script>

<template>
  <component :is="embedded ? 'section' : 'el-dialog'" :class="{ 'embedded-deletion': embedded }" :model-value="true" :title="`批量删除 · 任务 ${taskNumber}`" width="min(1120px, calc(100vw - 32px))" :close-on-click-modal="false" @close="emit('close')">
    <h3 v-if="embedded">删除进度与结果</h3>
    <el-empty v-if="!plan && !working && !error && readOnlyOpen" description="该任务还没有批量删除记录；可在配置列表勾选后删除，或选择删除整任务配置。" :image-size="64" />
    <p class="scope-note">范围：{{ plan?.selectedOnly || issueIds ? '仅本次选择的配置' : '该任务全部盘口、全部日期和档位的配置' }}。共享配置默认跳过，最后由你单独决定。本地历史记录保留。</p>
    <el-alert type="warning" :closable="false" show-icon title="永久删除远端配置后，本系统将阻止相关任务继续发布、下载及自动重建。已发布兑换码是否立即失效尚未验证。" />
    <el-alert v-if="otherTasks.length" class="section-gap" :type="plan?.sharedReview ? 'warning' : 'info'" :closable="false" show-icon :title="plan?.sharedReview ? `本次单独选择了共享配置，确认删除将同时影响任务：${otherTasks.join('、')}` : `共享配置默认不删除，未纳入普通确认；涉及其他任务：${otherTasks.join('、')}`" />
    <el-alert v-if="error" class="section-gap" type="error" :closable="false" :title="error" />
    <div class="summary section-gap" aria-live="polite">
      <strong>{{ stageTitle }}</strong>
      <span v-if="plan">有效配置 {{ totalCount }} 项<span v-if="skippedCount">，未创建或无有效 ID {{ skippedCount }} 项已跳过</span></span>
    </div>
    <el-alert v-if="plan?.scopeChanged" class="section-gap" type="warning" :closable="false" show-icon
      title="这份预检已过期。请重新预检并核对新清单，系统不会自动删除。">
      <el-button type="warning" plain :loading="working" :disabled="pageLoading" @click="restartPreview">
        {{ plan.selectedOnly ? '按原选中项重新预检' : '按当前任务重新预检' }}
      </el-button>
    </el-alert>
    <el-progress v-if="plan && totalCount && !plan.scopeChanged && (['CHECKING', 'CHECKED'].includes(plan.status) || executionStage)" class="section-gap" :percentage="progressPercent" :status="unknownCount || blockedCount ? 'warning' : undefined" :stroke-width="8" />
    <p v-if="plan?.status === 'CHECKING' && !plan.scopeChanged" class="scope-note section-gap">这里的进度是配置检查进度。检查结束后，还需要勾选确认并输入任务编号，才会提交删除。</p>
    <div v-if="plan" class="result-counts section-gap" aria-live="polite">
      <span>已删除 / 已确认不存在 <strong>{{ deletedCount }}</strong></span>
      <span v-if="keptCount">已明确保留 <strong>{{ keptCount }}</strong></span>
      <span v-if="sharedSkippedCount">共享跳过 / 默认不删除 <strong>{{ sharedSkippedCount }}</strong></span>
      <span>仍存在（上次核对） <strong>{{ presentCount }}</strong></span>
      <span>未执行 <strong>{{ unexecutedCount }}</strong></span>
      <span>预检受阻 <strong>{{ blockedCount }}</strong></span>
      <span>结果待核对 <strong>{{ unknownCount }}</strong></span>
      <span>{{ plan?.scopeChanged ? '原预检通过' : plan?.status === 'CHECKING' ? '已通过预检' : executionStage ? '尚待执行' : '可确认删除' }} <strong>{{ readyCount }}</strong></span>
    </div>
    <el-alert v-if="plan?.status === 'CHECKED' && !readyCount && blockedCount" class="section-gap" type="error" :closable="false" show-icon
      title="没有配置通过删除前检查，本轮未提交删除。请按下表具体原因处理后重新预检。" />
    <div v-if="permissionBlocked" class="scope-note section-gap">
      请由具备账号管理权限的管理员，在对应盘口和账号上开启“兑换码永久删除”能力。开启后返回此处重新预检，每次删除仍需确认。
      <el-link type="primary" href="/erp/remote-connections" target="_blank" rel="noopener">打开盘口与远端账号</el-link>
    </div>
    <p v-if="plan" class="scope-note section-gap">“存在性”来自原配置 ID 的只读核对，“未执行”表示尚未提交删除，两者可能重叠。核对时间按当前浏览器时区显示；超时或无权限不会算作已删除。</p>
    <el-alert v-if="unknownCount" class="section-gap" type="warning" :closable="false" show-icon
      :title="`${unknownCount} 项旧请求结果尚未确定，本轮继续时将排除。可先核对并预检其余项，确认后继续；不会重复提交这些旧请求。`" />
    <el-table v-if="totalCount" v-loading="pageLoading" :data="visibleRows" max-height="400" row-key="issueId" class="section-gap">
      <el-table-column label="盘口 / 兑换日" min-width="160"><template #default="{ row }">{{ row.plan?.parameters.marketName || '—' }}<br>{{ row.plan?.parameters.claimDate || '—' }}</template></el-table-column>
      <el-table-column prop="configurationId" label="配置 ID" width="100" />
      <el-table-column label="兑换码 / 奖励" min-width="155"><template #default="{ row }">{{ row.plan?.remote.giftCode || row.plan?.parameters.code || row.plan?.remote.description || '—' }}<br><span v-if="row.plan">任务奖励 {{ row.plan.parameters.bonusMin }}–{{ row.plan.parameters.bonusMax }}</span></template></el-table-column>
      <el-table-column label="共享任务" min-width="150"><template #default="{ row }">{{ row.sharedTasks.join('、') || '—' }}</template></el-table-column>
      <el-table-column label="远端存在性 / 核对时间" min-width="185"><template #default="{ row }"><strong>{{ existenceLabel(row) }}</strong><div>{{ checkedTime(row.plan?.observation?.checkedAt) }}</div><div v-if="row.plan?.observation">{{ row.plan.observation.message }}</div></template></el-table-column>
      <el-table-column label="执行状态 / 说明" min-width="240"><template #default="{ row }"><strong>{{ statusLabel(row.status) }}</strong><div>{{ row.message }}</div><el-button v-if="row.status === 'UNKNOWN'" link type="primary" :disabled="working" @click="keepConfiguration(row.issueId, row.sharedTasks)">核验并明确保留</el-button></template></el-table-column>
    </el-table>
    <el-pagination v-if="totalCount > pageSize" class="section-gap" layout="total, prev, pager, next"
      :page-size="pageSize" :current-page="currentPage" :total="totalCount" :disabled="pageLoading"
      @update:current-page="loadPage($event)" />
    <section v-if="sharedSkippedCount && !plan?.scopeChanged" class="shared-decision section-gap">
      <div class="summary"><h4>共享配置（{{ sharedSkippedCount }} 项，默认不删除）</h4><el-button :disabled="!canChooseShared" @click="toggleSharedDecision">{{ sharedDecisionOpen ? '收起，保留共享配置' : '单独选择共享配置' }}</el-button></div>
      <p class="scope-note">这些配置也被其他任务使用，已自动跳过。{{ readyCount ? '先完成本轮非共享项，再决定是否处理共享配置。' : '保持当前状态即可保留；需要删除时，请主动选择具体项，再单独预检和确认。' }}</p>
      <template v-if="sharedDecisionOpen">
        <el-table v-loading="pageLoading" :data="sharedVisible" row-key="issueId" max-height="320" @selection-change="updateSharedSelection">
          <el-table-column type="selection" width="44" :selectable="() => Boolean(canChooseShared)" />
          <el-table-column label="盘口 / 兑换日" min-width="150"><template #default="{ row }">{{ row.plan?.parameters.marketName || '—' }}<br>{{ row.plan?.parameters.claimDate || '—' }}</template></el-table-column>
          <el-table-column prop="configurationId" label="配置 ID" width="100" />
          <el-table-column label="兑换码" min-width="160"><template #default="{ row }">{{ row.plan?.remote.giftCode || row.plan?.parameters.code || '—' }}</template></el-table-column>
          <el-table-column label="其他受影响任务" min-width="180"><template #default="{ row }">{{ row.sharedTasks.filter((task: string) => task !== taskNumber).join('、') }}</template></el-table-column>
        </el-table>
        <el-pagination v-if="sharedSkippedCount > pageSize" class="section-gap" layout="total, prev, pager, next"
          :page-size="pageSize" :current-page="sharedPage" :total="sharedSkippedCount" :disabled="pageLoading"
          @update:current-page="loadPage($event, true)" />
        <div class="shared-selection-actions"><span>本页已选 {{ selectedSharedIds.length }} 项，未勾选的继续保留</span><el-button type="warning" :disabled="!canChooseShared || !selectedSharedIds.length" @click="prepareSelectedShared">单独预检所选共享配置（{{ selectedSharedIds.length }}）</el-button></div>
      </template>
    </section>
    <el-alert v-if="plan?.sharedReview" class="section-gap" type="warning" :closable="false" show-icon title="当前仅预检你主动选择的共享配置；还需在下方确认共享影响并输入任务编号，才会提交删除。" />
    <div v-if="plan?.status === 'CHECKED' && !plan.scopeChanged && readyCount" class="confirmation section-gap">
      <p class="scope-note">本次将处理所有页中通过预检的 {{ readyCount }} 项；排除 {{ excludedCount }} 项（共享跳过、已删除、明确保留、结果不明或预检受阻）。</p>
      <el-checkbox v-model="acknowledged">{{ plan.sharedReview ? `已核对所选 ${readyCount} 项共享配置及其他任务影响，确认单独永久删除` : `已核对本次 ${readyCount} 项非共享配置，确认删除；共享项继续保留` }}</el-checkbox>
      <el-input v-model="enteredTaskNumber" :placeholder="`请输入任务编号 ${taskNumber}`" aria-label="输入任务编号确认批量删除" :disabled="working" />
    </div>
    <p v-if="executionStage" class="scope-note section-gap">关闭窗口会停止提交后续删除；当前已提交的请求仍会完成核验。再次打开可查看进度。结果不明时只读核对，不重复删除。</p>
    <p v-else class="scope-note section-gap">当前处于删除前预检阶段。关闭只结束预检；只有勾选确认、输入正确任务编号并点击“确认永久删除”后，才会提交删除。</p>
    <div class="deletion-actions">
      <el-button @click="emit('close')">{{ working ? (executionStage ? '关闭并停止后续删除' : '关闭并停止后续预检') : '关闭' }}</el-button>
      <el-button v-if="plan" :disabled="working" @click="refresh">刷新进度</el-button>
      <el-button v-if="plan && (plan.busy || ['PAUSED', 'RUNNING'].includes(plan.status))" :disabled="working" @click="reconcile">只读核对结果</el-button>

      <el-button v-if="plan && !plan.scopeChanged && ['CHECKED', 'PAUSED', 'RUNNING', 'FINISHED', 'STOPPED'].includes(plan.status)" :disabled="working" @click="prepareRemaining">核对并预检剩余项</el-button>
      <el-button v-if="plan?.status === 'CHECKING' && !plan.busy && !plan.scopeChanged" :disabled="working" @click="resume">继续预检</el-button>
      <el-button v-if="plan?.status === 'CHECKED' && !plan.scopeChanged && readyCount" type="danger" :disabled="!canConfirm" :loading="working" @click="confirm">确认永久删除 {{ readyCount }} 个{{ plan.sharedReview ? '共享' : '' }}配置</el-button>
    </div>
  </component>
</template>

<style scoped>
.embedded-deletion { padding: 20px; border: 1px solid var(--el-border-color); border-radius: 8px; background: var(--el-bg-color); }
.embedded-deletion h3 { margin: 0 0 16px; font-size: 16px; }
.shared-decision { padding: 16px; border: 1px solid var(--el-border-color); border-radius: 8px; }
.shared-decision h4 { margin: 0; font-size: 14px; }
.shared-selection-actions { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; margin-top: 12px; color: var(--el-text-color-secondary); }
.deletion-actions { display: flex; justify-content: flex-end; flex-wrap: wrap; gap: 8px; margin-top: 20px; }
.deletion-actions :deep(.el-button + .el-button) { margin-left: 0; }
.embedded-deletion .deletion-actions { position: sticky; bottom: 0; z-index: 2; padding: 12px 0; border-top: 1px solid var(--el-border-color); background: var(--el-bg-color); }
.scope-note { color: var(--el-text-color-secondary); line-height: 1.6; margin: 0 0 12px; }
.section-gap { margin-top: 16px; }
.summary { display: flex; justify-content: space-between; gap: 16px; flex-wrap: wrap; font-variant-numeric: tabular-nums; }
.result-counts { display: flex; flex-wrap: wrap; gap: 8px 24px; color: var(--el-text-color-secondary); font-variant-numeric: tabular-nums; }
.result-counts strong { color: var(--el-text-color-primary); }
:deep(.el-table__body .cell) { color: var(--el-text-color-regular); }
.confirmation { display: flex; flex-direction: column; align-items: flex-start; gap: 8px; }
.confirmation .el-input { max-width: 320px; }
.confirmation .el-checkbox { height: auto; max-width: 100%; align-items: flex-start; white-space: normal; }
.confirmation :deep(.el-checkbox__label) { min-width: 0; white-space: normal; line-height: 1.5; }
.confirmation :deep(.el-checkbox__input) { margin-top: 3px; }
@media (max-width: 600px) {
  .embedded-deletion .deletion-actions { position: static; }
}
</style>
