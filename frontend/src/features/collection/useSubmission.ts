import { useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import { problem, type Access } from './sources'

export function useSubmission<T>(
  access: Access,
  prepare: () => () => Promise<T>,
  success: (result: T) => void,
  upload = false,
) {
  const [error, setError] = useState('')
  const [state, setState] = useState<'idle' | 'saving' | 'retry' | 'stale'>('idle')
  const pending = useRef<null | (() => Promise<T>)>(null)

  async function submit() {
    if (state === 'saving' || state === 'stale') return
    setState('saving')
    setError('')
    try {
      if (!(await access.verify())) {
        setState('stale')
        setError('登录状态已变化，请重新核对身份和来源。')
        return
      }
      // 网络中断后沿用第一次提交的内容和去重键。
      pending.current ??= prepare()
      const result = await pending.current()
      pending.current = null
      setState('idle')
      success(result)
    } catch (e) {
      const retry = e instanceof ApiError && (e.status === 0 || e.status >= 500)
      const stale =
        e instanceof ApiError &&
        ([403, 404, 409].includes(e.status) ||
          e.code === 'SOURCE_NOT_APPROVED' ||
          e.code === 'INVALID_RESPONSE')
      if (!retry) pending.current = null
      setError(problem(e, upload))
      setState(retry ? 'retry' : stale ? 'stale' : 'idle')
    }
  }
  return { submit, error, state }
}
