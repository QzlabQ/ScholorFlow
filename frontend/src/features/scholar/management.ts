import { useRef, useState } from 'react'
import { ApiError, type createApiClient } from '@/api/client'
import type { components } from '@/api/generated/schema'
export type Settings = components['schemas']['PortalSettings']
export type Item = components['schemas']['PortalItem']
export type Access = {
  portal: string
  api: ReturnType<typeof createApiClient>
  verify: () => Promise<boolean>
  correctionLink: (target: {
    target_type: 'portal' | 'achievement'
    target_id: string
    expected_version: number
  }) => string
}
export type Owner = Access & { revoke: () => void }
export function denied(error: unknown) {
  return error instanceof ApiError && (error.status === 403 || error.status === 404)
}
export function problem(error: unknown) {
  return error instanceof ApiError
    ? error.message + ' 请求编号 ' + error.requestId
    : '请求无法确认，请重新核对。'
}
export async function readSettings({ api, portal }: Access, signal?: AbortSignal) {
  const { data } = await api.get('/portals/{portal_id}/settings', {
    path: { portal_id: portal },
    ...(signal && { signal }),
  })
  if (data.portal_id !== portal) throw new Error('门户编号不一致')
  return data
}
export async function findItem({ api, portal }: Access, id: string, signal?: AbortSignal) {
  for (let page = 1; ; page++) {
    const { data } = await api.get('/portals/{portal_id}/items', {
      path: { portal_id: portal },
      query: { page, page_size: 100 },
      ...(signal && { signal }),
    })
    if (data.page !== page || (data.has_next && !data.items.length)) throw new Error('分页不一致')
    const item = data.items.find((row) => row.achievement_id === id)
    if (item || !data.has_next) return item ?? null
  }
}

type Send<T> = () => Promise<T>
export function useSave<T>(owner: Owner, saved: (value: T) => void, conflict: () => Promise<void>) {
  const [busy, lock] = useState(false)
  const [message, report] = useState('')
  const [error, warn] = useState('')
  const [retry, setRetry] = useState<Send<T>>()
  const active = useRef(false)
  async function run(send: Send<T>) {
    if (active.current) return
    active.current = true
    lock(true)
    warn('')
    report('')
    try {
      if (!(await owner.verify())) {
        owner.revoke()
        return
      }
      const result = await send()
      setRetry(undefined)
      saved(result)
      report('已保存到本人门户。')
    } catch (e) {
      if (denied(e)) {
        owner.revoke()
        return
      }
      if (e instanceof ApiError && e.status === 409) {
        setRetry(undefined)
        try {
          await conflict()
          warn('版本已变化，已保留输入。请核对最新内容后再次保存。')
        } catch (cause) {
          if (denied(cause)) owner.revoke()
          else warn('暂时无法读取最新版本。' + problem(cause))
        }
      } else {
        const uncertain = e instanceof ApiError && (e.status === 0 || e.status >= 500)
        setRetry(uncertain ? () => send : undefined)
        warn((uncertain ? '结果未确认，请沿用原请求重试。' : '') + problem(e))
      }
    } finally {
      active.current = false
      lock(false)
    }
  }
  return {
    busy,
    error,
    message,
    run,
    retry: retry ? () => void run(retry) : undefined,
    clear: () => {
      warn('')
      report('')
    },
  }
}
