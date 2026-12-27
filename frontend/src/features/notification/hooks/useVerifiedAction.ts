import { useEffect, useRef, useState } from 'react'
import { errorText } from '../corrections'

// 提交和回执查询会发送私人内容，发送前再核对一次当前浏览器会话。
export function useVerifiedAction(verify: () => Promise<boolean>) {
  const active = useRef<AbortController | null>(null)
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  useEffect(() => () => active.current?.abort(), [])

  async function run(action: (signal: AbortSignal) => Promise<void>) {
    if (active.current) return
    const controller = new AbortController()
    active.current = controller
    setPending(true)
    setError('')
    try {
      if ((await verify()) && !controller.signal.aborted) await action(controller.signal)
    } catch (error) {
      if (!controller.signal.aborted) setError(errorText(error))
    } finally {
      active.current = null
      if (!controller.signal.aborted) setPending(false)
    }
  }

  return { run, pending, error, clearError: () => setError('') }
}
