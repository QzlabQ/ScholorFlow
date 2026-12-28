import { useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import { Button, ConfirmDialog } from '@/components/ui'
import { problem, type Access } from './matching'

type Operation = {
  title: string
  description: string
  confirmLabel: string
  send: () => Promise<void>
}

// 只有同一次提交的传输失败可以重试。版本冲突必须回到原件重新核对。
export function useSubmission(access: Access, onConflict?: () => void) {
  const [prompt, ask] = useState<Operation>()
  const [retry, setRetry] = useState<Operation>()
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const running = useRef(false)

  async function submit(operation: Operation) {
    if (running.current) return
    running.current = true
    ask(undefined)
    setSaving(true)
    setError('')
    try {
      if (!(await access.verify())) {
        setError('登录身份已变化，请重新核实权限。')
        return
      }
      setRetry(undefined)
      await operation.send()
    } catch (e) {
      const message = problem(e)
      if (e instanceof ApiError && e.status === 409) {
        setError(
          (onConflict
            ? '版本或处理状态已变化，请核对最新资料。'
            : '版本不符、已撤销或合并后有修订，请核对回执并交人工处理。') +
            ' 请求编号 ' +
            e.requestId,
        )
        onConflict?.()
      } else {
        if (e instanceof ApiError && (e.status === 0 || e.status >= 500)) setRetry(operation)
        if (e instanceof ApiError && e.status === 403) await access.verify().catch(() => false)
        setError(message)
      }
    } finally {
      running.current = false
      setSaving(false)
    }
  }

  const feedback = (
    <>
      {error && (
        <p className="text-sm text-danger" role="alert">
          {error}
        </p>
      )}
      {retry && (
        <div className="flex flex-wrap items-center gap-3 text-sm">
          <span>尚未收到确认，请用原请求重试。</span>
          <Button disabled={saving} onClick={() => void submit(retry)}>
            重试本次提交
          </Button>
        </div>
      )}
      {prompt && (
        <ConfirmDialog
          open
          title={prompt.title}
          description={prompt.description}
          confirmLabel={prompt.confirmLabel}
          onCancel={() => ask(undefined)}
          onConfirm={() => void submit(prompt)}
        />
      )}
    </>
  )
  return { ask, saving, locked: saving || !!retry, feedback }
}
