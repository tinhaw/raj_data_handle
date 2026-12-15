<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api, type GameJobs } from '@/api/client'
import { useSessionStore } from '@/stores/session'

const props = defineProps<{ taskId: number | string; members?: Array<{ id: number | string; remoteMarketName?: string }> }>()
const emit = defineEmits<{ managed: [boolean]; finished: [] }>()
const session = useSessionStore()
const editable = computed(() => session.user?.roles.includes('SUPER_ADMIN') ||
  ['REDEMPTION_STATS_SYNC', 'REDEMPTION_GENERATE', 'REDEMPTION_MANAGE'].every(k =>
    session.user?.permissions.some(p => p === '*' || p === k)))
const info = ref<GameJobs>()
const busy = ref(false)
const error = ref('')
const draft = ref<{ dailyTime: string; autoDelete: boolean; revision: number }>()
const labels: Record<string, string> = { QUEUED: '排队中', RUNNING: '执行中', BLOCKED: '待核对', DONE: '完成',
  WAITING: '待统计', SYNCING: '统计中', FAILED: '统计失败，未清理', COMPLETE: '统计完整', CANCELLED: '已取消' }
const creating = computed(() => info.value?.jobs.filter(j => j.kind === 'CREATE') || [])
const blocked = computed(() => creating.value.some(j => j.state === 'BLOCKED'))
const finished = computed(() => creating.value.every(j => j.state === 'DONE'))
const days = computed(() => {
  const jobs = new Map<string, GameJobs['jobs']>()
  for (const j of info.value?.jobs || []) if (j.kind === 'CLEANUP') {
    if (!jobs.has(j.business_day)) jobs.set(j.business_day, [])
    jobs.get(j.business_day)!.push(j)
  }
  return info.value?.days.map(d => {
    const items = jobs.get(d.business_day) || []
    const sum = (key: 'processed' | 'skipped' | 'total') => items.reduce((n, j) => n + j[key], 0)
    const issue = items.find(j => j.state === 'BLOCKED')
    const status = issue ? (issue.issue_id ? '账号 ' + issue.account_id + ' 待核对明细 ' + issue.issue_id : issue.reason || '待核对权限') : items.some(j => j.state === 'CANCELLED') ? '已取消' :
      sum('processed') === sum('total') ? '已结束' : '执行中'
    return { ...d, cleanup: items.length ? items.length + ' 个账号 · ' + status + ' · 已删除 ' + (sum('processed') - sum('skipped')) + ' / ' +
      sum('total') + ' · 跳过 ' + sum('skipped') : '未安排' }
  }) || []
})

let timer: ReturnType<typeof setTimeout> | undefined
let disposed = false
let sequence = 0
async function refresh() {
  const seq = ++sequence
  clearTimeout(timer)
  try {
    const result = await api.redemption.gameJobs(props.taskId)
    if (disposed || seq !== sequence) return
    error.value = ''
    emit('managed', result.managed)
    if (!result.managed) return
    const changed = info.value && ((!finished.value && result.jobs.filter(j => j.kind === 'CREATE').every(j => j.state === 'DONE')) ||
      info.value.days.some((d, i) => d.state !== result.days[i]?.state))
    info.value = result
    if (changed) emit('finished')
  } catch (e) { error.value = (e as Error).message }
  finally {
    if (!disposed && seq === sequence && (info.value || error.value)) {
      const active = info.value?.jobs.some(j => ['QUEUED', 'RUNNING'].includes(j.state))
      timer = setTimeout(refresh, active ? 4000 : 30000)
    }
  }
}
async function action(command: 'pause' | 'resume' | 'retry-stats' | 'resume-cleanup' | 'settings') {
  busy.value = true
  try {
    await api.redemption.gameControl(props.taskId, command, command === 'settings' ? draft.value : undefined)
    draft.value = undefined
    ElMessage.success('后台任务设置已更新')
  } catch (e) { ElMessage.error((e as Error).message) }
  finally { busy.value = false; await refresh() }
}
onMounted(refresh)
onUnmounted(() => { disposed = true; clearTimeout(timer) })
</script>

<template>
  <el-alert v-if="error" :title="error" type="warning" :closable="false" />
  <section v-if="info" class="game-progress" aria-label="小游戏后台任务">
    <div class="game-row">
      <strong>小游戏 · 多账号后台并行</strong>
      <span>每天 {{ info.schedule.daily_time }}（印度时间）统计前一天领取</span>
      <span>{{ info.schedule.auto_delete ? '四盘口统计完整后清理，跳过共享项' : '保留远端配置' }}</span>
      <el-button v-if="editable && !draft" link type="primary" @click="draft = { dailyTime: info.schedule.daily_time, autoDelete: info.schedule.auto_delete, revision: info.schedule.revision }">每日设置</el-button>
    </div>
    <div v-if="draft" class="game-row">
      <el-time-picker v-model="draft.dailyTime" format="HH:mm" value-format="HH:mm" :clearable="false" />
      <el-switch v-model="draft.autoDelete" :disabled="!info.schedule.authorized" active-text="统计后自动清理" />
      <span v-if="!info.schedule.authorized">创建时未授权清理</span>
      <span v-else-if="!draft.autoDelete">取消未执行的清理，重新开启只影响后续统计。已提交的删除无法撤回。</span>
      <el-button size="small" type="primary" :loading="busy" @click="action('settings')">保存</el-button>
      <el-button size="small" @click="draft = undefined">取消</el-button>
    </div>
    <div class="game-row">
      <span v-for="job in creating" :key="job.batch_id + '-' + job.account_id" :title="job.reason">
        {{ members?.find(m => String(m.id) === String(job.batch_id))?.remoteMarketName || '盘口 ' + job.market_id }}
        · 账号 {{ job.account_id }} · {{ job.processed }}/{{ job.total }} · {{ job.state === 'QUEUED' && (info.schedule.paused || blocked) ? '已暂停' : labels[job.state] }}
      </span>
      <el-button v-if="editable && !finished" size="small" :loading="busy"
        @click="action(info.schedule.paused || blocked ? 'resume' : 'pause')">{{ info.schedule.paused || blocked ? '继续创建' : '暂停创建' }}</el-button>
      <el-button v-if="editable && days.some(d => d.state === 'FAILED')" size="small" :loading="busy" @click="action('retry-stats')">重试失败日期统计</el-button>
    </div>
    <div v-if="info.jobs.some(j => j.kind === 'CLEANUP' && j.state === 'BLOCKED')" class="game-row game-warning">
      清理暂停。请在明细中核对删除状态和账号权限。结果不明的删除不会重发。
      <el-button v-if="editable && info.schedule.auto_delete" size="small" :loading="busy" @click="action('resume-cleanup')">核对后继续清理</el-button>
    </div>
    <div v-for="job in creating.filter(j => j.reason)" :key="job.batch_id + '-' + job.account_id" class="game-warning">账号 {{ job.account_id }} · 明细 {{ job.issue_id }} · {{ job.reason }}</div>
    <el-table :data="days" size="small" max-height="205">
      <el-table-column prop="business_day" label="兑换日期" width="125" />
      <el-table-column label="领取统计" min-width="135"><template #default="{ row }">{{ labels[row.state] }}</template></el-table-column>
      <el-table-column label="领取次数" width="100"><template #default="{ row }">{{ row.claims ?? '—' }}</template></el-table-column>
      <el-table-column label="人数（盘口内去重）" width="165"><template #default="{ row }">{{ row.users_count ?? '—' }}</template></el-table-column>
      <el-table-column prop="cleanup" label="远端清理" min-width="245" />
    </el-table>
  </section>
</template>

<style scoped>
.game-progress { border: 1px solid var(--el-border-color); border-radius: 8px; padding: 12px 16px; margin-block: 12px; font-size: 13px; }
.game-row { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 18px; margin-bottom: 10px; }
.game-warning { color: var(--el-color-warning); margin-bottom: 8px; }
</style>
