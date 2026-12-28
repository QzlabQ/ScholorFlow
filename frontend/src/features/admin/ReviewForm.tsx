import { useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import { Button, Card, ConfirmDialog, StatusBadge } from '@/components/ui'
import {
  actions,
  describeError,
  prepareReview,
  statuses,
  types,
  type Action,
  type ReviewItem,
  type ReviewSession,
} from './reviews'

export function ReviewStatus({ item }: { item: ReviewItem }) {
  return (
    <div className="flex flex-wrap gap-2">
      <StatusBadge
        label={statuses[item.review_status]}
        tone={
          item.review_status === 'reviewed'
            ? 'success'
            : item.review_status === 'pending'
              ? 'warning'
              : 'danger'
        }
      />
      <StatusBadge
        label={item.visibility === 'public' ? '已公开' : '私有'}
        tone={item.visibility === 'public' ? 'info' : 'neutral'}
      />
    </div>
  )
}

type Props = {
  session: ReviewSession
  items: ReviewItem[]
  batch: boolean
  close: (notice?: string) => void
}

function choices(item: ReviewItem): Action[] {
  if (item.visibility === 'public') return ['withdraw']
  if (item.review_status === 'reviewed') return ['publish', 'reject']
  return item.review_status === 'pending' ? ['approve', 'reject'] : ['approve']
}

export function ReviewForm({ session, items, batch, close }: Props) {
  const available: Action[] = batch ? ['batch'] : choices(items[0]!)
  const [action, setAction] = useState(available[0]!)
  const [reason, setReason] = useState('')
  const [confirm, setConfirm] = useState(false)
  const [busy, setBusy] = useState(false)
  const [problem, setProblem] = useState('')
  const [refresh, setRefresh] = useState(false)
  const retry = useRef<ReturnType<typeof prepareReview> | null>(null)
  const decision = actions[action]
  const target = batch ? `选中的 ${items.length} 项成果` : `《${items[0]!.title}》`

  async function submit() {
    setConfirm(false)
    if (busy || refresh) return
    setBusy(true)
    setProblem('')
    try {
      if (!(await session.verify())) {
        setProblem('登录信息已变化，请重新核对账号和成果。')
        setRefresh(true)
        return
      }
      const send = retry.current ?? prepareReview(session.api, items, action, reason.trim())
      retry.current = send
      await send()
      close(
        batch
          ? `已通过 ${items.length} 项成果，全部保持私有。`
          : `${target}已完成「${decision.label}」，${decision.visibility === 'public' ? '现已公开' : '当前为私有'}。`,
      )
    } catch (error) {
      const conflict = error instanceof ApiError && error.status === 409
      const transient = error instanceof ApiError && (error.status === 0 || error.status >= 500)
      if (!transient) {
        retry.current = null
        setRefresh(true)
      }
      const hint = conflict
        ? batch
          ? '批量审核发生冲突，整批未通过。'
          : '这项成果已发生变化，未提交本次决定。'
        : transient
          ? '本次结果尚未确认，可以用原请求重试。'
          : '请重新读取队列并核对结果。'
      setProblem(hint + ' ' + describeError(error))
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="grid items-start gap-5 xl:grid-cols-[minmax(0,1fr)_23rem]">
      <Card title={batch ? `核对 ${items.length} 项待审成果` : '核对成果'}>
        <div className="divide-y divide-line">
          {items.map((item) => (
            <article className="grid gap-3 py-4 first:pt-0 last:pb-0" key={item.achievement_id}>
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-sm text-muted">
                  {types[item.type]} · 版本 {item.record_version}
                </span>
                <ReviewStatus item={item} />
              </div>
              <h3 className="text-lg font-semibold wrap-anywhere text-ink">{item.title}</h3>
              <dl className="grid grid-cols-[5rem_minmax(0,1fr)] gap-2 text-sm wrap-anywhere">
                <dt className="text-muted">成果编号</dt>
                <dd>{item.achievement_id}</dd>
                <dt className="text-muted">来源编号</dt>
                <dd>{item.source_ids.join('、') || '暂无来源记录'}</dd>
                <dt className="text-muted">质量提示</dt>
                <dd className={item.quality_flags.length ? 'text-warning' : ''}>
                  {item.quality_flags.join('、') || '暂无标记'}
                </dd>
              </dl>
            </article>
          ))}
        </div>
      </Card>
      <Card title="审核决定" className="xl:sticky xl:top-5">
        <form
          className="grid gap-5"
          onSubmit={(e) => {
            e.preventDefault()
            if (reason.trim() && !refresh && !busy) setConfirm(true)
          }}
        >
          <fieldset className="grid gap-3" disabled={busy || refresh || !!problem}>
            <legend className="sr-only">选择操作</legend>
            {available.map((value) => (
              <label
                key={value}
                className="flex cursor-pointer items-start gap-2 rounded-(--radius-sm) border border-line p-3 has-checked:border-primary has-checked:bg-(--primary-soft)"
              >
                <input
                  className="mt-1 accent-primary"
                  type="radio"
                  name="decision"
                  value={value}
                  checked={action === value}
                  onChange={() => setAction(value)}
                />
                <span>
                  <strong className="block">{actions[value].label}</strong>
                  <span className="text-sm text-muted">{actions[value].hint}</span>
                </span>
              </label>
            ))}
            <label className="grid gap-2 font-semibold">
              审核理由
              <textarea
                className="rounded-(--radius-sm) border border-line p-3 font-normal"
                rows={4}
                maxLength={2000}
                required
                value={reason}
                onChange={(e) => setReason(e.target.value)}
                placeholder="请说明核对依据和作出决定的原因"
              />
            </label>
          </fieldset>
          {problem && (
            <p role="alert" className="text-sm wrap-anywhere text-danger">
              {problem}
            </p>
          )}
          <div className="flex flex-wrap justify-between gap-2">
            <Button variant="secondary" disabled={busy} onClick={() => close()}>
              {refresh || problem ? '刷新审核队列' : '返回队列'}
            </Button>
            {!refresh && (
              <Button
                type="submit"
                loading={busy}
                disabled={!reason.trim()}
                variant={action === 'withdraw' || action === 'reject' ? 'danger' : 'primary'}
              >
                {problem ? '重试原请求' : decision.label}
              </Button>
            )}
          </div>
        </form>
      </Card>
      <ConfirmDialog
        title={decision.label}
        description={target + '。' + decision.hint}
        confirmLabel={'确认' + decision.label}
        open={confirm}
        onCancel={() => setConfirm(false)}
        onConfirm={() => void submit()}
      />
    </div>
  )
}
