import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(new URL('../apps/erp-compat/web/package.json', import.meta.url))
const ts = require('typescript')
const source = readFileSync(new URL('../apps/erp-compat/web/src/modules/redemption/RedemptionCampaignPage.vue', import.meta.url), 'utf8')
const code = source.slice(source.indexOf('function selectableDetailIssue('), source.indexOf('function showTaskDeletion('))
  + source.slice(source.indexOf('const deletingIssueId = ref<'), source.indexOf('const checkingRecovery = ref(false)'))

function fixture({ manage = true, failId, pending = false } = {}) {
  const calls = [], messages = []
  const issues = [
    { id: 1, remoteConfigurationId: 'fixture-one', workflowStatus: 'REMOTE_DELETED' },
    { id: 2, remoteConfigurationId: 'fixture-two', workflowStatus: 'REMOTE_DELETE_PENDING' },
    { id: 3, remoteConfigurationId: 'fixture-three', workflowStatus: 'CREATED' },
  ]
  let release
  const context = vm.createContext({ String, Boolean, Error, Set,
    ref: value => ({ value }),
    canGenerate: { value: manage }, detailMode: { value: true },
    detailRows: { value: issues }, stopped: () => false,
    selectedGroup: { value: { detail: { batch: { id: 'batch-one' }, issues } } },
    selectedDeletionIds: { value: [] }, selectedDeletionReconcileIds: { value: [] },
    updateSelectedFailedIssues: () => {}, isFailedRemoteCreation: issue => issue.workflowStatus === 'FAILED',
    deletionHeld: issue => ['REMOTE_DELETED', 'REMOTE_DELETE_PENDING'].includes(issue.workflowStatus),
    refreshRecoveryGroups: async () => calls.push('refresh'), showTaskDeletion: () => calls.push('deletion-dialog'),
    ElMessage: Object.fromEntries(['success', 'warning', 'info'].map(kind => [kind, text => messages.push([kind, text])])),
    api: { redemption: {
      reconcileDeletion: async id => {
        calls.push(['read', id])
        if (pending) await new Promise(resolve => { release = resolve })
        if (id === failId) throw Error('Synthetic read failure')
        return { status: id === 1 ? 'DELETED' : 'UNKNOWN', message: 'Fixture observation' }
      },
      previewDeletion: async () => { throw Error('Unexpected deletion preview') },
      confirmDeletion: async () => { throw Error('Unexpected deletion submission') },
    } },
  })
  vm.runInContext(ts.transpileModule(code, { compilerOptions: { target: ts.ScriptTarget.ES2022 } }).outputText, context)
  return { context, issues, calls, messages, release: () => release?.(),
    select: rows => context.updateDetailSelection(rows), run: () => context.reconcileSelectedDeletions(),
    state: expression => vm.runInContext(expression, context) }
}

test('mixed selection separates reconciliation from deletion and only reads held rows', async () => {
  const f = fixture(); f.select(f.issues)
  assert.equal(JSON.stringify(f.context.selectedDeletionIds.value), '[3]')
  assert.equal(JSON.stringify(f.context.selectedDeletionReconcileIds.value), '[1,2]')
  assert.equal(f.context.selectableDetailIssue(f.issues[0]), true)
  await f.run()
  assert.deepEqual(f.calls, [['read', 1], ['read', 2], 'refresh'])
  assert.equal(f.state('deletionReconcileResults.value.length'), 2)
  assert.match(f.state('deletionReconcileProgress.value'), /已确认删除 1，已保留 0，结果待核对 1/)
  assert.equal(f.messages.some(([kind]) => kind === 'success'), false)
})

test('one read failure is reported and does not stop remaining selected reads', async () => {
  const f = fixture({ failId: 1 }); f.select(f.issues); await f.run()
  assert.deepEqual(f.calls, [['read', 1], ['read', 2], 'refresh'])
  assert.equal(f.state('deletionReconcileResults.value[0].status'), 'CHECK_FAILED')
  assert.equal(f.state('reconcilingDeletionResults.value'), false)
})

test('read-only users and an empty selection cannot submit a bulk check', async () => {
  const readonly = fixture({ manage: false }); readonly.select(readonly.issues); await readonly.run()
  const empty = fixture(); await empty.run()
  assert.equal(readonly.calls.length, 0); assert.equal(empty.calls.length, 0)
})

test('busy bulk checks cannot submit twice and stop further reads after leaving the batch', async () => {
  const f = fixture({ pending: true }); f.select(f.issues)
  const first = f.run(); await f.run()
  assert.equal(f.calls.length, 1)
  assert.equal(f.context.selectableDetailIssue(f.issues[0]), false)
  f.context.selectedGroup.value = { detail: { batch: { id: 'another-batch' }, issues: [] } }
  f.release(); await first
  assert.deepEqual(f.calls, [['read', 1], 'refresh'])
  assert.match(f.state('deletionReconcileProgress.value'), /已核对 1 \/ 2/)
})

test('a held row in task detail always reconciles instead of starting a new deletion plan', async () => {
  const f = fixture(); await f.context.deleteRemoteConfiguration(f.issues[0])
  assert.deepEqual(f.calls, [['read', 1], 'refresh'])
})
