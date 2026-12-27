import { useEffect, useState, type SubmitEvent } from 'react'
import { Link } from 'react-router'
import { ApiError } from '@/api/client'
import { Button, Input } from '@/components/ui'
import { stateNames, uuid, type CorrectionApi, type Receipt } from '../corrections'
import { useVerifiedAction } from '../hooks/useVerifiedAction'

type Props = {
  api: CorrectionApi
  verify: () => Promise<boolean>
}

export type Ticket = { receipt: Receipt; token: string }

function Result({ receipt }: { receipt: Receipt }) {
  return (
    <div role="status" className="rounded-lg bg-zinc-50 px-5 py-4">
      <div className="flex items-center justify-between">
        <span className="text-muted">办理状态</span>
        <strong className="text-ink">{stateNames[receipt.state]}</strong>
      </div>
      <p className="mt-2 text-muted">
        回执号 <span className="ml-2 font-mono text-text">{receipt.receipt_no}</span>
      </p>
    </div>
  )
}

export function IssuedReceipt({
  ticket,
  signedIn,
  reset,
}: {
  ticket: Ticket
  signedIn: boolean
  reset: () => void
}) {
  const [visible, setVisible] = useState(false)
  const [copyStatus, setCopyStatus] = useState('')
  useEffect(() => {
    const conceal = () => setVisible(false)
    window.addEventListener('blur', conceal)
    return () => window.removeEventListener('blur', conceal)
  }, [])

  async function copy(value: string, label: string) {
    try {
      await navigator.clipboard.writeText(value)
      setCopyStatus(label + '已复制。')
    } catch {
      setCopyStatus('浏览器未允许复制，请手动选中并保存。')
    }
  }
  return (
    <section className="mx-auto grid max-w-2xl gap-5 rounded-xl border border-line bg-white p-8">
      <div>
        <h2 className="text-xl font-bold text-ink">申请已提交</h2>
        <p className="mt-2 text-muted">
          请在离开本页前保存回执号和私密凭据。任何同时持有两者的人都能查询办理状态。
        </p>
      </div>
      <Result receipt={ticket.receipt} />
      <div>
        <label htmlFor="ticket" className="font-semibold text-ink">
          私密凭据
        </label>
        <div className="mt-2 flex gap-3">
          <input
            id="ticket"
            readOnly
            autoComplete="off"
            className="min-w-0 grow rounded-md border border-zinc-300 px-3 font-mono"
            type={visible ? 'text' : 'password'}
            value={ticket.token}
          />
          <Button variant="secondary" onClick={() => setVisible(!visible)}>
            {visible ? '隐藏凭据' : '显示凭据'}
          </Button>
        </div>
        <div className="mt-3 flex gap-5 text-primary">
          <button onClick={() => void copy(ticket.receipt.receipt_no, '回执号')}>复制回执号</button>
          <button onClick={() => void copy(ticket.token, '私密凭据')}>复制私密凭据</button>
          <span role="status" className="text-muted">
            {copyStatus}
          </span>
        </div>
      </div>
      <div className="flex items-center gap-6 border-t border-line pt-5">
        <Link className="font-semibold text-primary hover:underline" to="/corrections?view=receipt">
          回执查询
        </Link>
        {signedIn && (
          <Link className="font-semibold text-primary hover:underline" to="/corrections?view=mine">
            查看我的申请
          </Link>
        )}
        <Button className="ml-auto" variant="secondary" onClick={reset}>
          继续提交
        </Button>
      </div>
    </section>
  )
}

export function ReceiptLookup({ api, verify }: Props) {
  const action = useVerifiedAction(verify)
  const [receipt, setReceipt] = useState<Receipt>()
  const [invalid, setInvalid] = useState('')
  function clear() {
    setReceipt(undefined)
    setInvalid('')
    action.clearError()
  }
  function lookup(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault()
    const fields = new FormData(event.currentTarget)
    const number = String(fields.get('receipt_no')).trim().toLowerCase()
    const token = String(fields.get('token')).trim()
    clear()
    if (!uuid.test(number)) return setInvalid('请输入完整的回执号。')
    if (!/^[!-~]{16,512}$/.test(token)) return setInvalid('请填写提交时取得的完整私密凭据。')
    void action.run(async (signal) => {
      const result = await api
        .get('/receipts/{receipt_no}', {
          path: { receipt_no: number },
          receiptToken: token,
          signal,
        })
        .catch((error: unknown) => {
          if (error instanceof ApiError && error.status === 404)
            throw new ApiError(
              404,
              'NOT_FOUND',
              error.requestId,
              '未查到回执，请核对回执号和私密凭据。',
            )
          throw error
        })
      if (result.data.receipt_no.toLowerCase() !== number)
        throw new ApiError(200, 'INVALID_RESPONSE', result.requestId)
      setReceipt(result.data)
    })
  }

  return (
    <section className="mx-auto max-w-2xl rounded-xl border border-line bg-white p-8">
      <h2 className="text-lg font-bold text-ink">凭回执查询进度</h2>
      <p className="mt-1 text-muted">
        仅显示办理状态。用账号提交的申请，可登录原账号在“我的申请”查看处理决定。
      </p>
      <form
        className="mt-6 grid gap-5"
        autoComplete="off"
        method="post"
        noValidate
        onSubmit={lookup}
        onChange={clear}
        onReset={clear}
      >
        <fieldset className="grid gap-4" disabled={action.pending}>
          <Input
            label="回执号"
            name="receipt_no"
            autoComplete="off"
            placeholder="请输入回执号"
            required
          />
          <Input
            label="私密凭据"
            name="token"
            type="password"
            autoComplete="off"
            placeholder="请输入提交时取得的私密凭据"
            required
          />
          <div className="mt-1 flex gap-3">
            <Button type="submit" loading={action.pending} className="bg-ink! hover:bg-zinc-800!">
              查询进度
            </Button>
            <Button type="reset" variant="secondary">
              清空
            </Button>
          </div>
        </fieldset>
        {(invalid || action.error) && (
          <p role="alert" className="text-danger">
            {invalid || action.error}
          </p>
        )}
        {receipt && <Result receipt={receipt} />}
      </form>
    </section>
  )
}
