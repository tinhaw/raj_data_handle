import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(new URL('../apps/web/package.json', import.meta.url))
const ts = require('typescript')
const vue = require('vue')
const source = readFileSync(new URL('../apps/web/src/composables/useRemoteAccountEnabled.ts', import.meta.url), 'utf8')
const compiled = ts.transpileModule(source, {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
}).outputText

function fixture({ manage = true, enabled = true, isDefault = false, configured = true, fail = false, pending = false } = {}) {
  const calls = []
  const account = { id: 'fixture-account', enabled, isDefault, credentialConfigured: configured,
    capabilities: { ANALYSIS_READ: true }, sessionStatus: 'AVAILABLE' }
  const accounts = vue.ref([account])
  let resolveRequest
  const context = vm.createContext({ exports: {}, require: name => {
    if (name === 'vue') return vue
    if (name === 'element-plus') return { ElMessage: Object.fromEntries(
      ['success', 'warning', 'error'].map(kind => [kind, message => calls.push([kind, message])]),
    ) }
    if (name.endsWith('/client')) return { apiErrorMessage: (_, fallback) => fallback }
    if (name.endsWith('/remoteAccounts')) return { updateRemoteAccount: async (id, payload) => {
      calls.push(['patch', id, payload])
      if (fail) throw Error('Synthetic failure')
      if (pending) await new Promise(resolve => { resolveRequest = resolve })
      return { ...account, ...payload, sessionStatus: 'MISSING' }
    } }
    throw Error(`Unexpected import: ${name}`)
  } })
  vm.runInContext(compiled, context)
  const state = context.exports.useRemoteAccountEnabled(accounts, vue.ref(manage), () => calls.push(['refreshTotp']))
  return { account, accounts, calls, ...state, resolve: () => resolveRequest?.() }
}

test('switching a backup account saves only its enabled flag and applies the server response', async () => {
  const f = fixture()
  await f.setAccountEnabled(f.account, false)
  const patch = f.calls.find(call => call[0] === 'patch')
  assert.equal(JSON.stringify(patch.slice(1)), '["fixture-account",{"enabled":false}]')
  assert.equal(f.accounts.value[0].enabled, false)
  assert.equal(f.accounts.value[0].sessionStatus, 'MISSING')
  assert.equal(f.accounts.value[0].capabilities.ANALYSIS_READ, true)
  assert.equal(f.calls.filter(call => call[0] === 'refreshTotp').length, 1)
  assert.equal(f.enabledBusy[f.account.id], undefined)
})

test('enabling a configured backup account works without changing the market', async () => {
  const f = fixture({ enabled: false })
  await f.setAccountEnabled(f.account, true)
  assert.equal(f.accounts.value[0].enabled, true)
  assert.equal(JSON.stringify(f.calls.find(call => call[0] === 'patch')[2]), '{"enabled":true}')
})

test('read-only users, default-account disable and incomplete-credential enable cannot submit', async () => {
  for (const options of [{ manage: false }, { isDefault: true }, { enabled: false, configured: false }]) {
    const f = fixture(options)
    await f.setAccountEnabled(f.account, !f.account.enabled)
    assert.equal(f.calls.some(call => call[0] === 'patch'), false)
  }
})

test('a failed save retains the displayed state and clears the loading indicator', async () => {
  const f = fixture({ fail: true })
  await f.setAccountEnabled(f.account, false)
  assert.equal(f.accounts.value[0].enabled, true)
  assert.equal(f.calls.some(call => call[0] === 'success' || call[0] === 'refreshTotp'), false)
  assert.ok(f.calls.some(call => call[0] === 'error'))
  assert.equal(f.enabledBusy[f.account.id], undefined)
})

test('a pending row cannot submit twice and does not change state until the server responds', async () => {
  const f = fixture({ pending: true })
  const first = f.setAccountEnabled(f.account, false)
  assert.equal(f.enabledBusy[f.account.id], true)
  assert.equal(f.accounts.value[0].enabled, true)
  await f.setAccountEnabled(f.account, false)
  assert.equal(f.calls.filter(call => call[0] === 'patch').length, 1)
  f.resolve()
  await first
  assert.equal(f.accounts.value[0].enabled, false)
})

test('guards use the current row when an older caller still has a stale account object', async () => {
  const f = fixture()
  f.accounts.value = [{ ...f.account, isDefault: true }]
  await f.setAccountEnabled(f.account, false)
  assert.equal(f.calls.some(call => call[0] === 'patch'), false)
})
