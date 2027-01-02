/**
 * 加载层：把插件临时拷进 0.2.0-rc.2 的安装层真 import + apply()，
 * 用本地 HTTP stub 走完四个工具的 execute，验证工具定义与返回格式。
 */
import { cpSync, mkdirSync, rmSync } from 'node:fs'
import { createServer } from 'node:http'
import { join, resolve } from 'node:path'
import { spawn } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const SRC = resolve(fileURLToPath(new URL('.', import.meta.url)))
const RC2 = 'D:/文档/deepseek-harness/versions/0.2.0-rc.2/node_modules'
const TARGET = join(RC2, 'dsh-mc-host-test')
const FILES = ['index.js', 'bridge.js', 'package.json']

mkdirSync(TARGET, { recursive: true })
for (const f of FILES) cpSync(join(SRC, f), join(TARGET, f))

const stub = createServer((req, res) => {
  let body = ''
  req.on('data', c => { body += c })
  req.on('end', () => {
    if (req.url === '/state') res.end('-108,62,-170|-1|sand|water|day|20|20|chestx1,applex4|salmon')
    else if (req.url === '/act') res.end(body ? 'ok 1' : 'err seq')
    else if (req.url === '/events') res.end('done -108,62,-170 water')
    else if (req.url === '/say') res.end('ok')
    else if (req.url.startsWith('/look')) res.end('iVBORw0KGgo=')
    else { res.statusCode = 404; res.end('err') }
  })
})
await new Promise(r => stub.listen(0, '127.0.0.1', r))
const endpoint = `http://127.0.0.1:${stub.address().port}`

const CHILD = `
import assert from 'node:assert/strict'
const m = await import('./index.js')
assert.equal(m.name, 'mc-starlight-bridge', '插件名')
assert.deepEqual(m.inject, ['tools'], 'inject 最小集，不裸调未声明服务')
const tools = []
const ctx = { tools: { register: t => tools.push(t) }, logger: { info: () => {} } }
m.apply(ctx, { enabled: true, endpoint: ${JSON.stringify(endpoint)}, timeoutMs: 2000 })
assert.deepEqual(tools.map(t => t.name), ['mc_state','mc_act','mc_events','mc_say','mc_look'], '五工具按序注册')
for (const t of tools) {
  assert.equal(typeof t.execute, 'function', t.name + ' 有 execute')
  assert.ok(t.output && t.output.schema, t.name + ' 有输出 schema')
  const wantType = t.name === 'mc_look' ? 'object' : 'string'
  assert.equal(t.output.schema.type, wantType, t.name + ' schema 类型')
}
const read = async (t, a) => JSON.parse(await t.execute(a, {}))
const state = await read(tools[0], {})
assert.equal(state.error, undefined, '状态调用无错: ' + JSON.stringify(state))
assert.ok(state.state.includes('20|20|chestx1,applex4|salmon'), '状态含血量/饱食/背包/附近')
assert.equal((await read(tools[1], { seq: 'mine2' })).accepted, 'ok 1', '按键序列（含左键挖掘）')
assert.equal((await read(tools[1], { seq: '' })).error, 'seq 不能为空', '空序列被拒')
assert.equal((await read(tools[2], {})).events, 'done -108,62,-170 water', '事件回执')
assert.equal((await read(tools[3], { text: '你好' })).sent, 'ok', '说话')
assert.equal((await read(tools[3], { text: '' })).error, 'text 不能为空', '空说话被拒')
// mc_look 声明 object schema，内核直接收对象；不能 return json(...) 返回字符串
const lookRaw = await tools[4].execute({ width: 192 }, {})
assert.equal(typeof lookRaw, 'object', 'mc_look 直接返回对象（不是 JSON 字符串）')
assert.ok(!Array.isArray(lookRaw), 'mc_look 返回非数组对象')
const look = lookRaw
assert.ok(look.text.includes('① 我看到') && look.text.includes('② 程序检测到') && look.text.includes('③ 不确定'), '看图三段式感知')
assert.equal(look.imageError, '宿主没有 attachments 服务', '无附件服务时明确降级')
console.log('ok  - 加载层全部通过')
`

const res = await new Promise(resolve => {
  const child = spawn(process.execPath, ['--input-type=module', '-e', CHILD], { cwd: TARGET })
  let stdout = '', stderr = ''
  child.stdout.on('data', c => { stdout += c })
  child.stderr.on('data', c => { stderr += c })
  child.on('close', status => resolve({ status, stdout, stderr }))
})
try {
  if (res.status !== 0) {
    console.error('status=', res.status, '\nstdout=', res.stdout, '\nstderr=', res.stderr)
    process.exitCode = 1
  } else {
    process.stdout.write(res.stdout)
  }
} finally {
  stub.close()
  rmSync(TARGET, { recursive: true, force: true })
}
