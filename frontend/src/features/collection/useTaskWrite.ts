import { useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import type { Access } from './sources'

type Result = components['schemas']['TaskReceipt']
type Attempt = {
  send: () => Promise<Result>
  check: () => Promise<{ status: 'unknown' | 'changed' | 'unchanged'; message: string }>
}
type Pending = { attempt: Attempt; requestId: string; canRetry: boolean }
export function useTaskWrite(access: Access, done: (r: Result) => void, conflict?: () => void) {
  const [busy, setBusy] = useState(false)
  const [error, warn] = useState('')
  const [pending, save] = useState<Pending>()
  const active = useRef(false)
  async function check(attempt: Attempt, requestId: string) {
    warn('正在核对上次请求的结果。')
    try {
      const { status, message } = await attempt.check()
      save(
        status === 'changed' ? undefined : { attempt, requestId, canRetry: status === 'unchanged' },
      )
      warn(message + ' 请求编号 ' + requestId)
      return status === 'unchanged'
    } catch {
      save({ attempt, requestId, canRetry: false })
      warn('暂时无法确认上次结果，请恢复连接后重新核对。请求编号 ' + requestId)
      return false
    }
  }
  async function run(attempt: Attempt, previous?: Pending) {
    if (active.current) return
    active.current = true
    setBusy(true)
    warn('')
    let verified = false
    try {
      verified = await access.verify()
      if (!verified) {
        warn('身份未确认，请重新进入任务页面。')
        return
      }
      if (previous) {
        const unchanged = await check(attempt, previous.requestId)
        if (!previous.canRetry || !unchanged) return
      }
      const result = await attempt.send()
      save(undefined)
      done(result)
    } catch (e) {
      if (!verified) {
        warn('暂时无法核实身份，请恢复连接后再试。')
        return
      }
      if (
        e instanceof ApiError &&
        (e.status === 0 || e.status >= 500 || e.code === 'INVALID_RESPONSE')
      ) {
        await check(attempt, e.requestId)
      } else {
        save(undefined)
        if (e instanceof ApiError && e.status === 409) conflict?.()
        warn(
          e instanceof ApiError
            ? e.message + ' 请求编号 ' + e.requestId
            : e instanceof Error
              ? e.message
              : '请核对任务结果。',
        )
      }
    } finally {
      active.current = false
      setBusy(false)
    }
  }
  return {
    busy,
    error,
    run,
    retry: pending ? () => void run(pending.attempt, pending) : undefined,
    canRetry: pending?.canRetry,
  }
}
