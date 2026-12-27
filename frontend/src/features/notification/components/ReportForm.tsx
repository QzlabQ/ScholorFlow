import { useRef, useState, type SubmitEvent } from 'react'
import { Link } from 'react-router'
import { ApiError } from '@/api/client'
import type { Result } from '@/api/contract'
import { Button, Input } from '@/components/ui'
import {
  issueNames,
  targetNames,
  uuid,
  validEvidence,
  type CorrectionApi,
  type Submission,
} from '../corrections'
import { useVerifiedAction } from '../hooks/useVerifiedAction'
import { IssuedReceipt, type Ticket } from './ReceiptLookup'

type Props = {
  api: CorrectionApi
  verify: () => Promise<boolean>
  params: URLSearchParams
  signedIn: boolean
  appeal: boolean
}

type Attempt = {
  content: string
  send: (signal: AbortSignal) => Promise<Result<'post', '/corrections'>>
}

function validate(draft: Submission, version: string) {
  if (!uuid.test(draft.target_id)) return { field: 'target_id', message: '请输入完整的对象编号。' }
  if (!/^[1-9]\d*$/.test(version) || !Number.isSafeInteger(draft.expected_version))
    return { field: 'expected_version', message: '请填写从 1 开始的整数版本号。' }
  if (!draft.reason || draft.reason.includes('\0') || Array.from(draft.reason).length > 2000)
    return { field: 'reason', message: '请填写问题说明，最多 2000 个字符。' }
  if (!validEvidence(draft.evidence_url))
    return {
      field: 'evidence_url',
      message: '请填写可公开核实的 http:// 或 https:// 网址，最多 2048 个字符，不能包含登录凭据。',
    }
}

export function ReportForm({ api, verify, params, signedIn, appeal }: Props) {
  const initialType = params.get('target_type')
  const [type, setType] = useState<Submission['target_type']>(
    appeal
      ? 'portal'
      : initialType && Object.hasOwn(targetNames, initialType)
        ? (initialType as Submission['target_type'])
        : 'achievement',
  )
  const [reason, setReason] = useState('')
  const [invalid, setInvalid] = useState<ReturnType<typeof validate>>()
  const [ticket, setTicket] = useState<Ticket>()
  const attempt = useRef<Attempt | null>(null)
  const action = useVerifiedAction(verify)
  const fromDetail = initialType === type
  const label = appeal ? '提交申诉' : '提交纠错'
  const errorFor = (name: string) => (invalid?.field === name ? invalid.message : '')

  function submit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = event.currentTarget
    const fields = new FormData(form)
    const version = String(fields.get('expected_version')).trim()
    const body: Submission = {
      target_type: type,
      target_id: String(fields.get('target_id')).trim().toLowerCase(),
      expected_version: Number(version),
      issue_type: appeal ? 'ownership' : (fields.get('issue_type') as Submission['issue_type']),
      reason: reason.trim(),
      evidence_url: String(fields.get('evidence_url')).trim(),
    }
    const problem = validate(body, version)
    setInvalid(problem)
    if (problem) {
      const input = form.elements.namedItem(problem.field)
      if (input instanceof HTMLElement) input.focus()
      return
    }
    void action.run(async (signal) => {
      // 结果不明时重用之前的请求键和正文，修改过的内容才作为新提交。
      const content = JSON.stringify(body)
      if (attempt.current?.content !== content) {
        attempt.current = { content, send: api.prepare('post', '/corrections', { body }).send }
      }
      const response = await attempt.current.send(signal)
      const { data, receiptToken, location, requestId } = response
      if (!receiptToken || location !== '/api/v1/receipts/' + data.receipt_no)
        throw new ApiError(
          201,
          'INVALID_RESPONSE',
          requestId,
          '回执信息不一致，请核实结果，避免重复提交。',
        )
      attempt.current = null
      setReason('')
      setTicket({ receipt: data, token: receiptToken })
    })
  }

  if (ticket)
    return <IssuedReceipt ticket={ticket} signedIn={signedIn} reset={() => setTicket(undefined)} />

  return (
    <div className="grid grid-cols-[minmax(0,1fr)_310px] items-start gap-6">
      <form
        method="post"
        noValidate
        autoComplete="off"
        className="rounded-xl border border-line bg-white p-6 [@media(max-height:800px)]:py-4"
        onSubmit={submit}
        onChange={() => {
          setInvalid(undefined)
          action.clearError()
        }}
      >
        <fieldset
          disabled={action.pending}
          className="grid min-w-0 gap-5 [--line:#d4d4d8] [@media(max-height:800px)]:gap-3"
        >
          <div className="grid grid-cols-[148px_minmax(0,1fr)_110px] gap-4">
            <label className="grid content-start gap-1.5 font-semibold text-ink">
              对象类型
              <select
                className="h-10 rounded-md border border-line bg-white px-3 font-normal text-text"
                value={type}
                disabled={appeal}
                onChange={(event) => setType(event.target.value as Submission['target_type'])}
              >
                {Object.entries(targetNames).map(([value, name]) => (
                  <option key={value} value={value}>
                    {name}
                  </option>
                ))}
              </select>
            </label>
            <Input
              key={'id-' + type}
              label="对象编号"
              name="target_id"
              required
              spellCheck={false}
              placeholder="请输入对象编号"
              className="w-full min-w-0"
              error={errorFor('target_id')}
              defaultValue={fromDetail ? (params.get('target_id') ?? '') : ''}
            />
            <Input
              key={'version-' + type}
              label="当前版本"
              name="expected_version"
              required
              inputMode="numeric"
              placeholder="版本号"
              className="w-full min-w-0"
              error={errorFor('expected_version')}
              defaultValue={fromDetail ? (params.get('expected_version') ?? '') : ''}
            />
          </div>
          {!appeal && (
            <fieldset className="flex flex-wrap gap-2">
              <legend className="mb-2 font-semibold text-ink">问题类别</legend>
              {Object.entries(issueNames)
                .filter(([value]) => value !== 'ownership')
                .map(([value, name]) => (
                  <label
                    key={value}
                    className="cursor-pointer rounded-md border border-line px-4 py-2 hover:bg-zinc-50 has-checked:border-primary has-checked:bg-(--primary-soft) has-checked:text-primary has-focus-visible:outline-2 has-focus-visible:outline-primary"
                  >
                    <input
                      className="sr-only"
                      type="radio"
                      name="issue_type"
                      value={value}
                      defaultChecked={value === 'metadata'}
                    />
                    {name}
                  </label>
                ))}
            </fieldset>
          )}
          <div>
            <div className="mb-1.5 flex justify-between">
              <label className="font-semibold text-ink" htmlFor="reason">
                问题说明
              </label>
              <span className="text-xs tabular-nums text-muted">
                {Array.from(reason.trim()).length} / 2000
              </span>
            </div>
            <textarea
              className="block min-h-32 w-full resize-y rounded-md border border-line px-3 py-2 placeholder:text-muted aria-invalid:border-danger [@media(max-height:800px)]:min-h-24"
              id="reason"
              required
              name="reason"
              value={reason}
              onChange={(event) => setReason(event.target.value)}
              aria-invalid={!!errorFor('reason')}
              aria-describedby={errorFor('reason') ? 'reason-error' : undefined}
              placeholder={
                appeal
                  ? '请说明该门户与您的关系，以及对当前归属有异议的原因。'
                  : '请指出有误的位置、当前内容和建议更正的内容。'
              }
            />
            {errorFor('reason') && (
              <p id="reason-error" className="mt-1 text-danger">
                {invalid?.message}
              </p>
            )}
          </div>
          <Input
            label="证据网址"
            name="evidence_url"
            type="url"
            required
            error={errorFor('evidence_url')}
            placeholder="https://"
            hint="请提供可供核实的公开网页，如出版机构页面或官方个人主页。"
          />
          {action.error && (
            <p role="alert" className="text-danger">
              {action.error}
            </p>
          )}
          <div className="flex items-center justify-between gap-4 border-t border-zinc-100 pt-4">
            <span className="text-[13px] text-muted">
              {signedIn
                ? '提交后可在“我的申请”查看进度和处理决定。'
                : '本次将匿名提交，请在提交后妥善保存回执。'}
            </span>
            <Button
              type="submit"
              loading={action.pending}
              className="min-h-10 shrink-0 bg-ink! px-6 hover:bg-zinc-800!"
            >
              {label}
            </Button>
          </div>
        </fieldset>
      </form>
      <aside className="grid gap-5 rounded-xl border border-line bg-white p-6">
        <h2 className="text-base font-bold text-ink">{appeal ? '申诉说明' : '填写说明'}</h2>
        <div>
          <h3 className="font-semibold text-ink">核对对象和版本</h3>
          <p className="mt-1 leading-6 text-muted">
            {appeal
              ? '请使用有争议的学者门户编号和门户版本，核对当前登录账号。'
              : type === 'contribution'
                ? '请填写署名记录的编号，版本号使用所属成果的当前版本。'
                : '从资料详情页进入时，页面会自动填入对象编号和当前版本。手动填写时请与原页面核对。'}
          </p>
        </div>
        <div>
          <h3 className="font-semibold text-ink">保护个人信息</h3>
          <p className="mt-1 leading-6 text-muted">
            请勿填写身份证号、私人联系方式或仅限本人访问的链接。
          </p>
        </div>
        <div className="border-t border-line pt-4">
          <h3 className="font-semibold text-ink">提交后如何查询？</h3>
          <p className="mt-1 leading-6 text-muted">
            {signedIn
              ? '在“我的申请”查看本人提交的记录和处理决定。'
              : '凭回执号和私密凭据查询办理状态，只有回执号无法查询。'}
          </p>
          <Link
            className="mt-2 inline-block font-medium text-primary hover:underline"
            to={signedIn ? '/corrections?view=mine' : '/corrections?view=receipt'}
          >
            {signedIn ? '查看我的申请' : '查询回执'}
          </Link>
        </div>
      </aside>
    </div>
  )
}
