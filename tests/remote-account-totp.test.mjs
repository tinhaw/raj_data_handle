import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(new URL('../apps/web/package.json', import.meta.url))
const ts = require('typescript')
const vue = require('vue')
const source = readFileSync(new URL('../apps/web/src/composables/useRemoteAccountTotp.ts', import.meta.url), 'utf8')
const compiled = ts.transpileModule(source, {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
}).outputText

function fixture() {
  let now = 59000
  let mount, unmount, tick
  const pending = []
  const listeners = new Map()
  class Clock extends Date { static now() { return now } }
  const context = vm.createContext({
    exports: {}, Date: Clock,
    require: name => {
      if (name === 'vue') return { ...vue,
        onMounted: fn => { mount = fn }, onUnmounted: fn => { unmount = fn },
      }
      if (name.endsWith('/client')) return { apiErrorMessage: () => 'Synthetic request failure' }
      if (name.endsWith('/remoteAccounts')) return {
        generateRemoteAccountTotpCodes: () => new Promise((resolve, reject) => pending.push({ resolve, reject })),
      }
      throw Error(`Unexpected import: ${name}`)
    },
    setInterval: fn => { tick = fn; return 1 }, clearInterval: () => { tick = null },
    document: { hidden: false, addEventListener: (name, fn) => listeners.set(name, fn),
      removeEventListener: name => listeners.delete(name) },
    window: { addEventListener: (name, fn) => listeners.set(name, fn),
      removeEventListener: name => listeners.delete(name) },
  })
  vm.runInContext(compiled, context)
  const scope = vue.effectScope()
  const permission = vue.ref(true)
  const state = scope.run(() => context.exports.useRemoteAccountTotp(permission))
  mount()
  const snapshot = (timestamp, code = '006554') => ({
    generatedAt: new Date(timestamp).toISOString(),
    expiresAt: new Date((Math.floor(timestamp / 30000) + 1) * 30000).toISOString(),
    periodSeconds: 30,
    items: [{ accountId: 'managed', status: 'available', code }],
  })
  return { state, permission, pending, listeners, snapshot, tick: () => tick?.(),
    setTime: value => { now = value }, dispose: () => { unmount(); scope.stop() } }
}

test('copy preserves six digits and rejects an expired code even before the next timer tick', async () => {
  const f = fixture()
  const load = f.state.refresh()
  f.pending.shift().resolve(f.snapshot(59000))
  await load
  assert.equal(f.state.codeForCopy('managed'), '006554')
  f.setTime(60000)
  assert.equal(f.state.codeForCopy('managed'), null)
  f.dispose()
})

test('slow responses count against validity instead of extending the code lifetime', async () => {
  const f = fixture()
  const load = f.state.refresh()
  f.setTime(61000)
  f.pending.shift().resolve(f.snapshot(59000))
  await load
  assert.equal(f.state.codeForCopy('managed'), null)
  f.tick()
  assert.equal(f.state.remaining.value, 0)
  f.dispose()
})

test('an expiry refresh clears the old code and retries failures without a request storm', async () => {
  const f = fixture()
  const load = f.state.refresh()
  f.pending.shift().resolve(f.snapshot(59000))
  await load
  f.setTime(60000)
  f.tick()
  assert.equal(f.pending.length, 1)
  assert.equal(f.state.items.value.managed, undefined)
  f.pending.shift().reject(Error('Synthetic request failure'))
  await new Promise(resolve => setImmediate(resolve))
  f.tick()
  assert.equal(f.pending.length, 0)
  assert.ok(f.state.error.value)
  f.setTime(65000)
  f.tick()
  f.pending.shift().resolve(f.snapshot(65000, '123456'))
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(f.state.codeForCopy('managed'), '123456')
  f.dispose()
})

test('late responses cannot restore codes after permission revocation or leaving the page', async () => {
  const f = fixture()
  const load = f.state.refresh()
  f.permission.value = false
  await vue.nextTick()
  f.pending.shift().resolve(f.snapshot(59000))
  await load
  assert.equal(f.state.items.value.managed, undefined)
  assert.equal(f.state.codeForCopy('managed'), null)
  f.permission.value = true
  await vue.nextTick()
  f.dispose()
  f.pending.shift().resolve(f.snapshot(59000))
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(f.state.items.value.managed, undefined)
  assert.equal(f.listeners.size, 0)
})

test('a newer account reload wins over an older pending code response', async () => {
  const f = fixture()
  const oldLoad = f.state.refresh(), newLoad = f.state.refresh()
  const oldRequest = f.pending.shift(), newRequest = f.pending.shift()
  newRequest.resolve(f.snapshot(59000, '123456'))
  await newLoad
  oldRequest.resolve(f.snapshot(59000, '006554'))
  await oldLoad
  assert.equal(f.state.codeForCopy('managed'), '123456')
  f.dispose()
})
