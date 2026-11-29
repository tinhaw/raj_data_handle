import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import vm from 'node:vm'
import test from 'node:test'
const require = createRequire(new URL('../apps/web/package.json', import.meta.url))
const ts = require('typescript')
const source = readFileSync(new URL('../apps/web/src/views/RemoteAccountsView.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('async function setRedemptionDelete('), source.indexOf('function resetAccountForm('))
function fixture({manage=true, cancel=false, fail=false}={}) {
  const calls=[]
  const account={id:'fixture-account',sourceDisplayName:'RajWin',loginUsername:'sfhk1',capabilities:{ERP_REDEMPTION_DELETE:false,ERP_REDEMPTION_CREATE:true}}
  const context=vm.createContext({Boolean,
    canManage:{value:manage},redemptionDeleteBusy:{},accounts:{value:[account]},
    ElMessageBox:{confirm:async(...args)=>{calls.push(['confirm',...args]);if(cancel)throw Error('cancel')}},
    updateRemoteAccountCapabilities:async(id,caps)=>{calls.push(['save',id,caps]);if(fail)throw Error('synthetic failure');return {...account,capabilities:{...account.capabilities,...caps}}},
    ElMessage:{success:msg=>calls.push(['success',msg]),error:msg=>calls.push(['error',msg])},
    apiErrorMessage:err=>err.message,
  })
  vm.runInContext(ts.transpileModule(script,{compilerOptions:{target:ts.ScriptTarget.ES2022}}).outputText,context)
  return {calls,context,account}
}
test('canceling destructive capability grant leaves it off without saving',async()=>{
  const f=fixture({cancel:true});await f.context.setRedemptionDelete(f.account,true)
  assert.equal(f.calls.filter(c=>c[0]==='save').length,0)
  assert.equal(f.context.accounts.value[0].capabilities.ERP_REDEMPTION_DELETE,false)
  assert.equal(f.context.redemptionDeleteBusy[f.account.id],undefined)
})
test('explicit grant identifies account and only updates deletion capability',async()=>{
  const f=fixture();await f.context.setRedemptionDelete(f.account,true)
  const confirm=f.calls.find(c=>c[0]==='confirm');assert.match(confirm[1],/RajWin \/ sfhk1/);assert.match(confirm[1],/此次只开通能力/)
  const saves=f.calls.filter(c=>c[0]==='save');assert.equal(saves.length,1)
  assert.equal(JSON.stringify(saves[0][2]),'{"ERP_REDEMPTION_DELETE":true}')
  assert.equal(f.context.accounts.value[0].capabilities.ERP_REDEMPTION_CREATE,true)
})
test('failed capability save retains original disabled state and shows failure',async()=>{
  const f=fixture({fail:true});await f.context.setRedemptionDelete(f.account,true)
  assert.equal(f.context.accounts.value[0].capabilities.ERP_REDEMPTION_DELETE,false)
  assert.ok(f.calls.some(c=>c[0]==='error'));assert.equal(f.context.redemptionDeleteBusy[f.account.id],undefined)
})
test('view-only user cannot grant capability',async()=>{
  const f=fixture({manage:false});await f.context.setRedemptionDelete(f.account,true);assert.equal(f.calls.length,0)
})
test('revoking capability saves only disabled deletion grant without a remote operation',async()=>{
  const f=fixture();await f.context.setRedemptionDelete(f.account,false)
  assert.equal(f.calls.some(c=>c[0]==='confirm'),false)
  assert.equal(JSON.stringify(f.calls.find(c=>c[0]==='save')[2]),'{"ERP_REDEMPTION_DELETE":false}')
})
