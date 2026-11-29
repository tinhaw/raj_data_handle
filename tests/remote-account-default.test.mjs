import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(new URL('../apps/web/package.json', import.meta.url))
const ts = require('typescript'), vue = require('vue')
const source = readFileSync(new URL('../apps/web/src/composables/useRemoteAccountDefault.ts', import.meta.url), 'utf8')
const compiled = ts.transpileModule(source, { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS } }).outputText

function fixture({ manage = true, fail = false, pending = false, disabled = false } = {}) {
  const calls = []
  const accounts = vue.ref([
    { id: 'old', sourceId: 'a', enabled: true, isDefault: true },
    { id: 'new', sourceId: 'a', enabled: !disabled, isDefault: false },
    { id: 'other', sourceId: 'b', enabled: true, isDefault: true },
  ])
  let resolveRequest
  const context = vm.createContext({ exports: {}, require: name => {
    if (name === 'vue') return vue
    if (name === 'element-plus') return { ElMessage: Object.fromEntries(['warning', 'success', 'error'].map(kind => [kind, message => calls.push([kind, message])])) }
    if (name.endsWith('/client')) return { apiErrorMessage: (_, fallback) => fallback }
    if (name.endsWith('/remoteAccounts')) return {
      updateRemoteAccount: async (id, payload) => {
        calls.push(['patch', id, payload])
        if (pending) await new Promise(resolve => { resolveRequest = resolve })
        if (fail) throw Error('Synthetic lost response')
        return { ...accounts.value.find(item => item.id === id), isDefault: true }
      },
      fetchRemoteAccounts: async () => { calls.push(['reload']); return accounts.value.map(item => ({ ...item, isDefault: item.sourceId === 'a' ? item.id === 'new' : item.isDefault })) },
    }
    throw Error(`Unexpected import: ${name}`)
  } })
  vm.runInContext(compiled, context)
  const state = context.exports.useRemoteAccountDefault(accounts, vue.ref(manage))
  return { accounts, calls, ...state, resolve: () => resolveRequest?.() }
}

test('switches only the selected market after the server accepts the update', async () => {
  const f = fixture()
  await f.setDefaultAccount(f.accounts.value[1], true)
  assert.equal(JSON.stringify(f.calls.find(call => call[0] === 'patch').slice(1)), '["new",{"isDefault":true}]')
  assert.deepEqual(f.accounts.value.map(item => item.isDefault), [false, true, true])
})
test('read-only users, disabled accounts and turning off the default cannot submit', async () => {
  const readonly = fixture({ manage: false }); await readonly.setDefaultAccount(readonly.accounts.value[1], true)
  const disabled = fixture({ disabled: true }); await disabled.setDefaultAccount(disabled.accounts.value[1], true)
  const current = fixture(); await current.setDefaultAccount(current.accounts.value[0], false)
  for (const f of [readonly, disabled, current]) assert.equal(f.calls.some(call => call[0] === 'patch'), false)
})
test('prevents concurrent switches in the same market', async () => {
  const f = fixture({ pending: true }); const first = f.setDefaultAccount(f.accounts.value[1], true)
  await f.setDefaultAccount(f.accounts.value[1], true)
  assert.equal(f.calls.filter(call => call[0] === 'patch').length, 1)
  f.resolve(); await first
  assert.equal(f.defaultBusy.a, undefined)
})
test('reconciles the server state after a lost response', async () => {
  const f = fixture({ fail: true }); await f.setDefaultAccount(f.accounts.value[1], true)
  assert.ok(f.calls.some(call => call[0] === 'reload'))
  assert.deepEqual(f.accounts.value.map(item => item.isDefault), [false, true, true])
  assert.ok(f.calls.some(call => call[0] === 'error'))
})
