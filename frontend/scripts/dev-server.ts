import { existsSync } from 'node:fs'
import type { IncomingMessage } from 'node:http'
import { fileURLToPath } from 'node:url'
import type { ConfigEnv, ProxyOptions, ServerOptions } from 'vite'

const apiRoot = '/api/v1'

// OpenAPI 的路径只含固定资源名、UUID 和整数。查询串独立处理，保留原有编码。
const apiPath = /^\/api\/v1(?:\/[\w-]+)*\/?(?:\?|$)/

function apiProxy(): ProxyOptions {
  const urls = new WeakMap<IncomingMessage, string>()
  return {
    target: `http://127.0.0.1:${process.env.SF_DEV_API_PORT ?? '8080'}`,
    changeOrigin: false,
    bypass(req) {
      const url = req.url ?? ''
      // Vite 在 bypass 后和代理出错时会记录 req.url。仅在代理发出请求时恢复原地址。
      req.url = apiRoot
      if (!apiPath.test(url)) return false
      // 后端按原 Host、HTTPS 监听端口和浏览器的 Origin/Referer 比对来源。
      // 只有本机代理能填写转发信息，不能沿用客户端传入的值。
      for (const name of Object.keys(req.headers)) {
        if (name === 'forwarded' || name.startsWith('x-forwarded-')) delete req.headers[name]
      }
      req.headers['x-forwarded-proto'] = 'https'
      req.headers['x-forwarded-port'] = String(req.socket.localPort ?? 5173)
      urls.set(req, url)
    },
    configure(proxy) {
      proxy.on('start', (req) => {
        req.url = urls.get(req) ?? apiRoot
        urls.delete(req)
      })
      proxy.on('proxyRes', (_, req) => {
        req.url = apiRoot
      })
      proxy.on('error', (_, req) => {
        req.url = apiRoot
      })
    },
  }
}

export function devServer({ command, mode, isPreview }: ConfigEnv): ServerOptions {
  const local = {
    host: '127.0.0.1',
    port: Number(process.env.SF_DEV_PORT ?? '5173'),
    strictPort: true,
  }
  if (command !== 'serve' || isPreview || mode !== 'https') return local

  const cert = fileURLToPath(new URL('../../.local/https/localhost.pem', import.meta.url))
  const key = fileURLToPath(new URL('../../.local/https/localhost-key.pem', import.meta.url))
  if (!existsSync(cert) || !existsSync(key)) {
    throw new Error(
      '请先在仓库 .local/https/ 下准备本地信任的 localhost.pem 和 localhost-key.pem。',
    )
  }

  return {
    ...local,
    cors: false,
    https: { cert, key },
    proxy: { '^/api/v1(?:[/?]|$)': apiProxy() },
  }
}
