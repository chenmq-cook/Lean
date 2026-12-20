// Test-only byte transport. A single child hosts all HTTP requests, including
// long-lived SSE streams, so restart exercises the same persistent state.
const {createInterface} = require('node:readline')
const {spawn} = require('node:child_process')
const path = require('node:path')
module.exports = async function start(seed, env) {
  const child = spawn('python3', [path.join(__dirname, 'local-backend.py'), seed],
    {env, stdio: ['pipe', 'pipe', 'inherit']})
  const active = new Map()
  let serial = 0
  const ready = new Promise((resolve, reject) => {
    createInterface({input: child.stdout}).on('line', line => {
      const m = JSON.parse(line)
      if (m.ready) resolve()
      else active.get(m.id)?.(m)
    })
    child.on('exit', () => {
      reject(Error('fixture exited'))
      for (const receive of active.values()) receive({end: true})
    })
  })
  await ready
  function request(method, url, token, data, signal, consume) {
    return new Promise((resolve, reject) => {
      if (child.killed || signal?.aborted) return reject(Error('offline'))
      const id = ++serial
      const body = data ? JSON.stringify(data) : ''
      const raw = [method + ' ' + url + ' HTTP/1.1', 'Host: localhost', 'Connection: close',
        ...(token ? ['Authorization: Bearer ' + token] : []),
        ...(data ? ['Content-Type: application/json', 'Content-Length: ' + Buffer.byteLength(body)] : []),
        '', body].join('\r\n')
      let status, buffer = Buffer.alloc(0)
      const close = () => { active.delete(id); signal?.removeEventListener('abort', cancel) }
      const cancel = () => { close(); reject(Error('aborted')) }
      signal?.addEventListener('abort', cancel, {once: true})
      active.set(id, m => {
        if (m.end) {
          close()
          if (!status || consume) return reject(Error('disconnected'))
          return resolve({status, ok: status === 200, text: () => buffer.toString()})
        }
        buffer = Buffer.concat([buffer, Buffer.from(m.bytes, 'base64')])
        if (!status) {
          const at = buffer.indexOf('\r\n\r\n')
          if (at < 0) return
          status = Number(buffer.toString('ascii', 0, at).split(' ')[1])
          buffer = buffer.subarray(at + 4)
        }
        if (consume && buffer.length) {
          try { consume(buffer) } catch (e) { close(); reject(e) }
          buffer = Buffer.alloc(0)
        }
      })
      child.stdin.write(JSON.stringify({id, bytes: Buffer.from(raw).toString('base64')}) + '\n')
    })
  }
  return {request, kill: () => child.kill()}
}
