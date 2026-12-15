import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'
const require = createRequire(new URL('../apps/erp-compat/web/package.json', import.meta.url))
const ts = require('typescript')
const source = readFileSync(new URL('../apps/erp-compat/web/src/modules/redemption/RedemptionTaskDeletionDialog.vue', import.meta.url), 'utf8')
const script = source.split('<script setup lang="ts">')[1].split('</script>')[0].replace(/^import .*$/gm, '')
const job = (status, overrides = {}) => ({ id: 1, rowVersion: 1, taskId: 5, taskNumber: '202611120002', status, busy: false, items: [{ issueId: 10, configurationId: '3436', status: 'CHECKED', sharedTasks: ['202611120002'] }], ...overrides })
function fixture({ latest = null, next, props = {} } = {}) {
  const calls = []; let mounted, unmounted
  const context = vm.createContext({ Error, defineProps: () => ({taskId:5, taskNumber:'202611120002', ...props}), defineEmits: () => event => calls.push(event),
    ref: value => ({value}), computed: fn => ({get value(){ return fn() }}),
    onMounted: fn => {mounted=fn}, onUnmounted: fn => {unmounted=fn},
    api: {redemption: {
      latestTaskDeletion: async () => latest,
      previewTaskDeletion: async (...args) => {calls.push('preview');calls.push({previewArgs:args});return job('CHECKING')},
      nextTaskDeletion: async plan => {calls.push('next');return next ? next(plan) : job(plan.status === 'CHECKING' ? 'CHECKED' : 'FINISHED')},
      confirmTaskDeletion: async () => {calls.push('confirm');return job('RUNNING')},
      taskDeletion: async () => {calls.push('get');return latest},
      reconcileTaskDeletion: async () => {calls.push('read');return job('PAUSED')},
    }},
  })
  vm.runInContext(ts.transpileModule(script,{compilerOptions:{target:ts.ScriptTarget.ES2022}}).outputText,context)
  return {context,calls,mount:()=>mounted(),close:()=>unmounted(),value:expr=>vm.runInContext(expr,context)}
}
test('opening previews all configuration scopes without submitting deletion',async()=>{
  const f=fixture();await f.mount();assert.equal(f.value('plan.value.status'),'CHECKED')
  assert.ok(!f.calls.includes('confirm'));assert.equal(f.value('otherTasks.value.join(",")'),'')
  f.close();assert.ok(!f.calls.includes('confirm'))
})
test('task number and explicit acknowledgement are required before confirmation',async()=>{
  const f=fixture();await f.mount();await f.context.confirm();assert.ok(!f.calls.includes('confirm'))
  f.value("acknowledged.value=true;enteredTaskNumber.value='wrong'");await f.context.confirm();assert.ok(!f.calls.includes('confirm'))
  f.value("enteredTaskNumber.value='202611120002'");await f.context.confirm();assert.equal(f.calls.filter(x=>x==='confirm').length,1)
  assert.equal(f.value('plan.value.status'),'FINISHED')
})
test('opening an already confirmed job does not automatically continue destructive requests',async()=>{
  const f=fixture({latest:job('RUNNING')});await f.mount();assert.ok(!f.calls.includes('next'))
  await f.context.reconcile();assert.ok(f.calls.includes('read'));assert.ok(!f.calls.includes('confirm'));assert.ok(!f.calls.includes('next'))
})
test('closing during an in-flight item prevents any further item submissions',async()=>{
  let release
  const f=fixture({latest:job('RUNNING'),next:()=>new Promise(resolve=>{release=resolve})});await f.mount()
  const running=f.context.resume();await Promise.resolve();f.close();release(job('RUNNING'));await running
  assert.equal(f.calls.filter(x=>x==='next').length,1)
})
test('request loss stops execution and offers read-only reconciliation without reconfirming',async()=>{
  const f=fixture({latest:job('RUNNING'),next:async()=>{throw Error('synthetic timeout')}});await f.mount();await f.context.resume()
  assert.equal(f.calls.filter(x=>x==='next').length,1);assert.match(f.value('error.value'),/timeout/)
  await f.context.reconcile();assert.ok(!f.calls.includes('confirm'));assert.equal(f.calls.filter(x=>x==='next').length,1)
})

test('all blocked preflight reports zero deletion and cannot be confirmed',async()=>{
  const f=fixture({latest:job('CHECKED',{items:[{issueId:10,status:'BLOCKED',message:'本系统尚未开启“兑换码永久删除”能力',sharedTasks:[]}]})})
  await f.mount();assert.equal(f.value('stageTitle.value'),'预检未通过，尚未开始删除')
  assert.equal(f.value('deletedCount.value'),0);assert.equal(f.value('blockedCount.value'),1);assert.equal(f.value('unknownCount.value'),0)
  assert.equal(f.value('permissionBlocked.value'),true)
  f.value("acknowledged.value=true;enteredTaskNumber.value='202611120002'");await f.context.confirm()
  assert.equal(f.value('canConfirm.value'),false);assert.ok(!f.calls.includes('confirm'));assert.ok(!f.calls.includes('next'))
})
test('preflight progress counts blocked reads without claiming deletion progress',async()=>{
  const items=Array.from({length:30},(_,i)=>({issueId:i,status:i<14?'BLOCKED':'WAITING',sharedTasks:[]}))
  const f=fixture({latest:job('CHECKING',{busy:true,items})});await f.mount()
  assert.equal(f.value('stageTitle.value'),'删除前预检中（14/30），尚未开始删除')
  assert.equal(f.value('deletedCount.value'),0);assert.equal(f.value('executionStage.value'),false)
})
test('partial blocked preflight and unknown execution have separate counters',async()=>{
  const f=fixture({latest:job('PAUSED',{items:[
    {issueId:1,status:'BLOCKED',sharedTasks:[]},{issueId:2,status:'UNKNOWN',sharedTasks:[]},{issueId:3,status:'DELETED',sharedTasks:[]},{issueId:4,status:'CHECKED',sharedTasks:[]},
  ]})});await f.mount()
  assert.equal(f.value('stageTitle.value'),'删除已暂停，请先核对结果')
  assert.equal(f.value('blockedCount.value'),1);assert.equal(f.value('unknownCount.value'),1);assert.equal(f.value('deletedCount.value'),1)
  assert.equal(f.value('executionStage.value'),true);assert.ok(!f.calls.includes('next'))
})

test('recovery prepares a fresh remaining list without sending deletion and clears old consent',async()=>{
  const f=fixture({latest:job('PAUSED')});await f.mount()
  f.value("acknowledged.value=true;enteredTaskNumber.value='202611120002'")
  await f.context.prepareRemaining()
  assert.deepEqual(f.calls.filter(c=>['read','preview','next','confirm'].includes(c)),['read','preview','next'])
  assert.equal(f.value('plan.value.status'),'CHECKED')
  assert.equal(f.value('acknowledged.value'),false)
  assert.equal(f.value('enteredTaskNumber.value'),'')
  assert.equal(f.value('canConfirm.value'),false)
  await f.context.confirm();assert.ok(!f.calls.includes('confirm'))
})
test('unknown present and unsubmitted configurations use separate facts and truthful progress',async()=>{
  const f=fixture({latest:job('PAUSED',{items:[
    {issueId:1,status:'DELETED',sharedTasks:[]},
    {issueId:2,status:'UNKNOWN',sharedTasks:[],plan:{observation:{state:'PRESENT',checkedAt:'2026-11-13T00:00:00Z'}}},
    {issueId:3,status:'CHECKED',sharedTasks:[],plan:{observation:{state:'PRESENT',checkedAt:'2026-11-13T00:00:00Z'}}},
    {issueId:4,status:'BLOCKED',sharedTasks:[],plan:{observation:{state:'UNAVAILABLE',checkedAt:'2026-11-13T00:00:00Z'}}},
  ]})});await f.mount()
  assert.equal(f.value('progressPercent.value'),25)
  assert.equal(f.value('presentCount.value'),2)
  assert.equal(f.value('unexecutedCount.value'),2)
  assert.equal(f.value('excludedCount.value'),3)
  assert.equal(f.value('existenceLabel(plan.value.items[1])'),'仍存在（上次核对）')
  assert.equal(f.value('existenceLabel(plan.value.items[3])'),'本次无法确认')
  assert.equal(f.value('existenceLabel({status:"WAITING"})'),'尚未核对')
})
test('completed processing with exclusions is never presented as all deleted',async()=>{
  const f=fixture({latest:job('FINISHED',{items:[{issueId:1,status:'DELETED',sharedTasks:[]},{issueId:2,status:'KEPT',sharedTasks:[]}]})})
  await f.mount();assert.equal(f.value('stageTitle.value'),'本轮可执行项已处理，其他项未删除')
  assert.equal(f.value('progressPercent.value'),50)
})
test('closing during read-only recovery does not prepare or execute further requests',async()=>{
  const f=fixture({latest:job('PAUSED')});await f.mount()
  let release
  f.context.api.redemption.reconcileTaskDeletion=()=>new Promise(resolve=>{release=resolve})
  const recovery=f.context.prepareRemaining();await Promise.resolve();f.close();release(job('PAUSED'));await recovery
  assert.ok(!f.calls.includes('preview'));assert.ok(!f.calls.includes('next'));assert.ok(!f.calls.includes('confirm'))
})

test('selected preview freezes only the requested IDs and never confirms on opening', async () => {
  const f=fixture({props:{startNew:true,issueIds:[10,12],embedded:true,readOnlyOpen:true}})
  await f.mount()
  assert.deepEqual(f.calls.find(c=>c?.previewArgs).previewArgs,[5,[10,12]])
  assert.ok(!f.calls.includes('confirm'))
})
test('opening the progress page without a job does not create a deletion preview', async () => {
  const f=fixture({props:{readOnlyOpen:true,embedded:true}})
  await f.mount()
  assert.ok(!f.calls.includes('preview'));assert.ok(!f.calls.includes('next'))
  assert.equal(f.value('stageTitle.value'),'暂无删除进度')
})
test('remaining preview references the previous frozen job instead of expanding to the task', async () => {
  const f=fixture({latest:job('PAUSED',{selectedOnly:true}),props:{issueIds:[10]}})
  await f.mount();await f.context.prepareRemaining()
  assert.deepEqual(f.calls.find(c=>c?.previewArgs).previewArgs,[5,undefined,1])
  assert.ok(!f.calls.includes('confirm'))
})

test('all shared items are skipped even for an old CHECKED view and general acknowledgement cannot confirm', async () => {
  const f=fixture({latest:job('CHECKED',{items:[{issueId:10,status:'CHECKED',sharedTasks:['202611120001','202611120002']}]})})
  await f.mount();assert.equal(f.value('readyCount.value'),0);assert.equal(f.value('sharedSkippedCount.value'),1)
  assert.equal(f.value('stageTitle.value'),'预检结束，共享配置已默认跳过')
  f.value("acknowledged.value=true;enteredTaskNumber.value='202611120002'")
  await f.context.confirm();assert.ok(!f.calls.includes('confirm'))
  assert.equal(f.value('sharedDecisionOpen.value'),false);assert.equal(f.value('selectedSharedIds.value.length'),0)
})
test('shared selection waits for non-shared processing and always opens unchecked', async () => {
  const f=fixture({latest:job('CHECKED',{items:[
    {issueId:10,status:'CHECKED',sharedTasks:['202611120002']},
    {issueId:11,status:'SHARED_SKIPPED',sharedTasks:['202611120001','202611120002']},
  ]})});await f.mount()
  assert.equal(f.value('readyCount.value'),1);assert.equal(f.value('sharedSkippedCount.value'),1)
  assert.equal(f.value('canChooseShared.value'),false)
  f.value('selectedSharedIds.value=[11]');await f.context.prepareSelectedShared()
  assert.ok(!f.calls.includes('confirm'));assert.ok(!f.calls.includes('preview'))
  f.context.toggleSharedDecision();assert.equal(f.value('selectedSharedIds.value.length'),0)
})
test('explicit shared preview freezes only chosen items and resets every deletion acknowledgement', async () => {
  const f=fixture({latest:job('CHECKED',{items:[
    {issueId:11,status:'SHARED_SKIPPED',sharedTasks:['202611120001','202611120002']},
    {issueId:12,status:'SHARED_SKIPPED',sharedTasks:['202611120001','202611120002']},
  ]})});await f.mount()
  f.context.api.redemption.previewSharedTaskDeletion=async(plan,ids)=>{
    f.calls.push({sharedIds:[...ids],oldJob:plan.id});return job('CHECKED',{id:2,sharedReview:true,items:[{issueId:11,status:'CHECKED',sharedTasks:['202611120001','202611120002']}]})
  }
  f.context.updateSharedSelection([{issueId:11},{issueId:99}])
  f.value("acknowledged.value=true;enteredTaskNumber.value='202611120002'")
  await f.context.prepareSelectedShared()
  assert.deepEqual(f.calls.find(c=>c?.sharedIds),{sharedIds:[11],oldJob:1})
  assert.equal(f.value('readyCount.value'),1);assert.equal(f.value('plan.value.sharedReview'),true)
  assert.equal(f.value('acknowledged.value'),false);assert.equal(f.value('enteredTaskNumber.value'),'')
  assert.equal(f.value('selectedSharedIds.value.length'),0)
  assert.ok(!f.calls.includes('confirm'));await f.context.confirm();assert.ok(!f.calls.includes('confirm'))
})

const counts = overrides => ({ total: 61, skipped: 19939, checked: 1, ready: 1, shared: 0, present: 1,
  unexecuted: 61, kept: 0, deleted: 0, blocked: 0, unknown: 0, otherTasks: [], ...overrides })
const rows = (start, count) => Array.from({ length: count }, (_, i) => ({ issueId: i + start, status: 'WAITING', sharedTasks: [] }))

test('large previews count only real identities and merge each step without replacing the page', async () => {
  const latest = job('CHECKING', { counts: counts({}), items: rows(1,50) })
  const f = fixture({latest, props:{ readOnlyOpen: true }})
  await f.mount()
  assert.ok(!f.calls.includes('next'))
  assert.equal(f.value('stageTitle.value'), '删除前预检中（1/61），尚未开始删除')
  assert.equal(f.value('skippedCount.value'), 19939)
  const original = latest.items
  f.context.applyStep(latest, job('CHECKING',{counts: counts({checked:2}),items:[{issueId:2,status:'CHECKED'}], rowVersion:3}))
  assert.equal(latest.items, original)
  assert.equal(latest.items[1].status, 'CHECKED')
  assert.equal(latest.rowVersion, 3)
  f.context.api.redemption.taskDeletion = async () => job('CHECKING',{counts: counts({}), items:rows(51,11), rowVersion:3})
  await f.context.loadPage(2)
  assert.equal(f.value('visibleRows.value.length'), 11)
  f.context.applyStep(latest, job('CHECKED',{counts:counts({checked:61,ready:61}),items:[{issueId:4,status:'CHECKED'}]}))
  assert.equal(f.value('visibleRows.value[0].issueId'),51)
  assert.equal(f.value('readyCount.value'),61)
  assert.equal(f.value('progressPercent.value'),100)
  assert.equal(f.value('canConfirm.value'),false)
})
test('rounded 99.91 percent stays below 100 and zero valid configurations cannot be confirmed',async()=>{
  const f=fixture({latest:job('CHECKING',{busy:true,counts:counts({total:20000,checked:19982})})})
  await f.mount()
  assert.equal(f.value('progressPercent.value'),99)
  f.context.replacePlan(job('CHECKED',{items:[],counts:counts({total:0,skipped:20000,checked:0,ready:0})}))
  assert.equal(f.value('progressPercent.value'),0)
  assert.equal(f.value('canConfirm.value'),false)
  assert.match(f.value('stageTitle.value'),/无需删除/)
})
test('obsolete preview never auto-advances or inherits approval on restart',async()=>{
  const f=fixture({latest:job('CHECKING',{scopeChanged:true,counts:counts({total:19})})})
  await f.mount()
  assert.ok(!f.calls.includes('next'))
  f.value("acknowledged.value=true;enteredTaskNumber.value='202611120002'")
  f.context.api.redemption.restartTaskDeletionPreview=async()=>job('CHECKED',{id:2,counts:counts({ready:61,checked:61})})
  await f.context.restartPreview()
  assert.equal(f.value('plan.value.id'),2)
  assert.equal(f.value('acknowledged.value'),false)
  assert.equal(f.value('enteredTaskNumber.value'),'')
  assert.equal(f.value('canConfirm.value'),false)
  assert.ok(!f.calls.includes('confirm'))
})
test('legacy skipped rows are hidden and excluded from the denominator',async()=>{
  const f=fixture({latest:job('CHECKING',{busy:true,items:[...rows(1,61), ...rows(62,19939).map(i=>({...i,status:'SKIPPED'}))]})})
  await f.mount()
  assert.equal(f.value('visibleRows.value.length'),50)
  assert.equal(f.value('checkedCount.value'),0)
  assert.equal(f.value('totalCount.value'),61)
  await f.context.loadPage(2)
  assert.equal(f.value('visibleRows.value.length'),11)
})

test('an in-flight page cannot erase a newer incremental result', async () => {
  const latest = job('CHECKING', { counts: counts({}), items: rows(1,50) })
  const f = fixture({latest, props:{ readOnlyOpen: true }})
  await f.mount()
  let release
  f.context.api.redemption.taskDeletion = () => new Promise(resolve => { release = resolve })
  f.value('working.value=true')
  const loading = f.context.loadPage(2)
  f.context.applyStep(latest, job('CHECKING', {counts:counts({checked:51}),items:[{issueId:51,status:'CHECKED'}],rowVersion:3}))
  release(job('CHECKING',{counts:counts({checked:50}), items:rows(51,11), rowVersion:2}))
  await loading
  assert.equal(f.value('visibleRows.value[0].status'),'CHECKED')
  assert.equal(f.value('checkedCount.value'),51)
  assert.equal(f.value('plan.value.rowVersion'),3)
})
test('shared picker uses the shared page only and clears selection before switching pages',async()=>{
  const stats=counts({shared:61,ready:0,checked:61,otherTasks:['other']})
  const sharedRows=(start,n)=>rows(start,n).map(row=>({...row,status:'SHARED_SKIPPED',sharedTasks:['other']}))
  const f=fixture({latest:job('CHECKED',{counts:stats,items:sharedRows(1,50)})})
  await f.mount()
  f.context.api.redemption.taskDeletion=async (taskId,id,page,sharedOnly)=>{
    assert.equal(sharedOnly,true)
    return job('CHECKED',{counts:stats,items:page===1?sharedRows(1,50):sharedRows(51,11)})
  }
  await f.context.loadPage(1,true)
  f.context.updateSharedSelection([{issueId:1},{issueId:61}])
  assert.equal(f.value('selectedSharedIds.value.join(",")'),'1')
  await f.context.loadPage(2,true)
  assert.equal(f.value('selectedSharedIds.value.length'),0)
  assert.equal(f.value('sharedVisible.value.length'),11)
  assert.equal(f.value('visibleRows.value.length'),50)
  assert.equal(f.value('otherTasks.value.join(",")'),'other')
  assert.ok(!f.calls.includes('confirm'))
})
