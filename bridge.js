/** 纯 Node HTTP 客户端，不依赖 DSH 内核，便于独立测试。 */
import { request } from 'node:http'

export function callBridge(endpoint, path, { method = 'GET', body = '', timeoutMs = 3000 } = {}) {
  return new Promise(resolve => {
    let url
    try { url = new URL(path, endpoint) }
    catch (err) { resolve({ ok: false, error: 'bad endpoint: ' + err.message }); return }
    const req = request(url, {
      method,
      timeout: timeoutMs,
      headers: body ? { 'Content-Type': 'text/plain; charset=utf-8' } : {},
    }, res => {
      let raw = ''
      res.setEncoding('utf8')
      res.on('data', c => { raw += c })
      res.on('end', () => {
        const text = raw.trim()
        if (res.statusCode >= 400) resolve({ ok: false, error: `HTTP ${res.statusCode} ${text}` })
        else resolve({ ok: true, text })
      })
    })
    req.on('timeout', () => { req.destroy(); resolve({ ok: false, error: 'bridge timeout' }) })
    req.on('error', err => resolve({ ok: false, error: err.code === 'ECONNREFUSED' ? 'MC bridge not running' : String(err.message ?? err) }))
    if (body) req.write(body)
    req.end()
  })
}
