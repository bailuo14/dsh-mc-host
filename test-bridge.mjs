/** 协议层：起真实本地 HTTP stub，验证 callBridge 的四类请求与失败分支。 */
import { createServer } from 'node:http'
import assert from 'node:assert/strict'
import { callBridge } from './bridge.js'

const seen = []
const server = createServer((req, res) => {
  let body = ''
  req.on('data', c => { body += c })
  req.on('end', () => {
    seen.push({ method: req.method, url: req.url, body })
    if (req.url === '/state') res.end('-108,62,-170|-1|sand|water|day|20|20|oak_logx3,applex4|bailuo13')
    else if (req.url === '/events') res.end('chat bailuo13:hi\n')
    else if (req.url === '/act') res.end(body === 'w2' ? 'ok 1' : 'err seq')
    else if (req.url === '/say') res.end('ok')
    else if (req.url === '/slow') return // 不回，触发 timeout
    else { res.statusCode = 404; res.end('not found') }
  })
})
await new Promise(r => server.listen(0, '127.0.0.1', r))
const endpoint = `http://127.0.0.1:${server.address().port}`

const state = await callBridge(endpoint, '/state')
assert.equal(state.ok, true)
assert.ok(state.text.startsWith('-108,62,-170|-1|sand|water|day|20|20|'), '状态含坐标/朝向/方块/昼夜/血量/饱食')
assert.ok(state.text.includes('oak_logx3,applex4'), '状态含背包')
assert.ok(state.text.endsWith('|bailuo13'), '状态含附近实体')

const act = await callBridge(endpoint, '/act', { method: 'POST', body: 'w2' })
assert.equal(act.text, 'ok 1')
assert.equal(seen.at(-1).method, 'POST')

const events = await callBridge(endpoint, '/events')
assert.equal(events.text, 'chat bailuo13:hi')

const say = await callBridge(endpoint, '/say', { method: 'POST', body: JSON.stringify({ text: '来了' }) })
assert.equal(say.text, 'ok')
assert.equal(JSON.parse(seen.at(-1).body).text, '来了')

const notFound = await callBridge(endpoint, '/nope')
assert.equal(notFound.ok, false)
assert.match(notFound.error, /HTTP 404/)

const slow = await callBridge(endpoint, '/slow', { timeoutMs: 500 })
assert.equal(slow.ok, false)
assert.equal(slow.error, 'bridge timeout')

const bad = await callBridge('not a url', '/state')
assert.equal(bad.ok, false)
assert.match(bad.error, /bad endpoint/)

server.close()
console.log('ok  - 协议层全部通过')
