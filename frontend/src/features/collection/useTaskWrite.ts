import { useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import type { Access } from './sources'

type Result = components['schemas']['TaskReceipt']
type Send = () => Promise<Result>
export function useTaskWrite(access: Access, done: (r: Result) => void, conflict?: () => void) {
  const [busy, setBusy] = useState(false)
  const [error, warn] = useState('')
  const [pending, save] = useState<Send>()
  const active = useRef(false)
  async function run(send: Send) {
    if (active.current) return
    active.current = true
    setBusy(true)
    warn('')
    try {
      if (!(await access.verify())) throw new Error('登录状态已变化，请重新进入任务页面。')
      const result = await send()
      save(undefined)
      done(result)
    } catch (e) {
      if (e instanceof ApiError) {
        const transient = e.status === 0 || e.status >= 500
        save(transient ? () => send : undefined)
        if (e.status === 409) conflict?.()
        warn(
          (transient ? '结果尚未确认，请沿用原请求重试。' : e.message) + ' 请求编号 ' + e.requestId,
        )
      } else {
        save(undefined)
        warn(e instanceof Error ? e.message : '请重新核对办理结果。')
      }
    } finally {
      active.current = false
      setBusy(false)
    }
  }
  return { busy, error, run, retry: pending ? () => void run(pending) : undefined }
}
