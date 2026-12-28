import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import type { createAppClient } from '@/app/api'

type Api = ReturnType<typeof createAppClient>
type Account = components['schemas']['Account']
type Summary = components['schemas']['ClaimSummary']
type Detail = components['schemas']['ClaimDetail']
type Receipt = components['schemas']['ClaimReceipt']
type Decision = 'approved' | 'rejected'
type Filter = 'reviewing' | 'approved' | 'rejected'
const labels = { reviewing: '待审核', approved: '已通过', rejected: '已驳回' }

function problem(error: unknown) {
  return error instanceof ApiError
    ? `${error.message} 请求编号 ${error.requestId}`
    : '服务暂不可用，请稍后核对结果。'
}

export function ClaimReviewPage({
  api,
  account,
  verify,
}: {
  api: Api
  account: Account | null
  verify: () => Promise<boolean>
}) {
  const [filter, setFilter] = useState<Filter>('reviewing')
  const [page, setPage] = useState(1)
  const [list, setList] = useState<Summary[]>([])
  const [total, setTotal] = useState(0)
  const [selected, setSelected] = useState('')
  const [detail, setDetail] = useState<Detail | null>(null)
  const [checked, setChecked] = useState(false)
  const [reason, setReason] = useState('')
  const [proofs, setProofs] = useState<Record<string, 'ready' | 'forbidden' | 'missing' | 'error'>>(
    {},
  )
  const [confirmation, setConfirmation] = useState<Decision | null>(null)
  const [retry, setRetry] = useState<{
    send: () => Promise<{ data: Receipt }>
    decision: Decision
    applicationId: string
    version: number
  } | null>(null)
  const [busy, setBusy] = useState(false)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [conflict, setConflict] = useState(false)
  const [uncertain, setUncertain] = useState(false)
  const [checkingResult, setCheckingResult] = useState(false)
  const running = useRef(false)
  const proofUrls = useRef<string[]>([])
  const listGeneration = useRef(0)
  const detailGeneration = useRef(0)

  function clearProofs() {
    for (const url of proofUrls.current) URL.revokeObjectURL(url)
    proofUrls.current = []
    setProofs({})
  }

  const loadList = useCallback(
    async (state: Filter, number: number) => {
      const generation = ++listGeneration.current
      const { data } = await api.get('/claims', {
        query: { applicant_only: false, state, page: number, page_size: 20 },
      })
      if (generation === listGeneration.current) {
        setList(data.items)
        setTotal(data.total)
      }
    },
    [api],
  )

  const loadDetail = useCallback(
    async (id: string) => {
      const generation = ++detailGeneration.current
      const { data } = await api.get('/claims/{application_id}', {
        path: { application_id: id },
      })
      if (data.claim.application_id !== id) throw new Error('申请编号与详情不符')
      if (generation === detailGeneration.current) {
        setDetail(data)
        clearProofs()
      }
      return data
    },
    [api],
  )

  useEffect(() => {
    let active = true
    const generation = listGeneration
    Promise.resolve()
      .then(() => loadList(filter, page))
      .catch((cause) => {
        if (active) setError(problem(cause))
      })
      .finally(() => {
        if (active) setLoading(false)
      })
    return () => {
      active = false
      generation.current++
    }
  }, [filter, page, loadList])

  useEffect(() => {
    if (!selected) return
    let active = true
    const generation = detailGeneration
    Promise.resolve()
      .then(() => loadDetail(selected))
      .catch((cause) => {
        if (active) setError(problem(cause))
      })
    return () => {
      active = false
      generation.current++
    }
  }, [selected, loadDetail])

  useEffect(
    () => () => {
      for (const url of proofUrls.current) URL.revokeObjectURL(url)
    },
    [],
  )

  async function run(action: () => Promise<void>) {
    if (running.current) return
    running.current = true
    setBusy(true)
    setError('')
    setNotice('')
    try {
      await action()
    } catch (cause) {
      setError(problem(cause))
    } finally {
      running.current = false
      setBusy(false)
    }
  }

  function choose(id: string) {
    if (running.current) return
    detailGeneration.current++
    clearProofs()
    setSelected(id)
    setDetail(null)
    setChecked(false)
    setReason('')
    setConfirmation(null)
    setRetry(null)
    setConflict(false)
    setUncertain(false)
    setCheckingResult(false)
    setError('')
    setNotice('')
  }

  async function refresh() {
    setCheckingResult(true)
    try {
      let latest: Detail | null = null
      if (selected) {
        try {
          latest = await loadDetail(selected)
        } catch (cause) {
          if (!(cause instanceof ApiError && cause.status === 404)) throw cause
          detailGeneration.current++
          setDetail(null)
          clearProofs()
          setConfirmation(null)
          setRetry(null)
          setNotice('申请已移出当前可见范围，请核对队列。')
        }
      }
      await loadList(filter, page)
      setConflict(false)
      setUncertain(false)
      if (latest?.claim.state !== 'reviewing') setRetry(null)
    } finally {
      setCheckingResult(false)
    }
  }

  function download(id: string) {
    if (!detail) return
    void run(async () => {
      try {
        const { data } = await api.get('/claims/{application_id}/attachments/{attachment_id}', {
          path: { application_id: detail.claim.application_id, attachment_id: id },
        })
        const url = URL.createObjectURL(data instanceof Blob ? data : new Blob([data]))
        proofUrls.current.push(url)
        const link = document.createElement('a')
        link.href = url
        link.download = 'claim-proof'
        link.click()
        setProofs((current) => ({ ...current, [id]: 'ready' }))
      } catch (cause) {
        const state =
          cause instanceof ApiError && cause.status === 403
            ? 'forbidden'
            : cause instanceof ApiError && cause.status === 404
              ? 'missing'
              : 'error'
        setProofs((current) => ({ ...current, [id]: state }))
        setError(problem(cause))
      }
    })
  }

  function ask(decision: Decision) {
    if (
      !detail ||
      detail.claim.state !== 'reviewing' ||
      detail.claim.applicant_id === account?.account_id
    )
      return
    if (!checked) {
      setError('请先核验证据。')
      return
    }
    if (decision === 'rejected' && reason.trim().length < 10) {
      setError('驳回理由至少需要 10 个字符。')
      return
    }
    const ids = detail.evidence.attachment_ids ?? []
    if (ids.some((id) => proofs[id] !== 'ready')) {
      setError('请先读取并核对全部证明。')
      return
    }
    setError('')
    setConfirmation(decision)
  }

  async function submit(decision: Decision, pending?: NonNullable<typeof retry>) {
    if (!detail) return
    if (
      pending &&
      (pending.applicationId !== selected || pending.version !== detail.claim.version)
    ) {
      setRetry(null)
      setError('申请或版本已变化，请重新核对办理结果。')
      return
    }
    await run(async () => {
      if (!(await verify())) {
        setError('登录身份已变化，请重新进入审核页面。')
        return
      }
      const id = detail.claim.application_id
      const request =
        pending ??
        api.prepare('post', '/claims/{application_id}/decisions', {
          path: { application_id: id },
          body: {
            expected_version: detail.claim.version,
            decision,
            evidence_checked: checked,
            ...(decision === 'rejected' ? { reason: reason.trim() } : {}),
          },
        })
      setConfirmation(null)
      try {
        const { data } = await request.send()
        setRetry(null)
        setUncertain(false)
        setConflict(false)
        setNotice(`已${labels[decision]}。`)
        try {
          const latest = await loadDetail(id)
          await loadList(filter, page)
          if (latest.claim.state !== data.state) setNotice('已读取最新办理结果，请核对。')
        } catch (cause) {
          setError(`决定已提交，但刷新结果失败。${problem(cause)}`)
        }
      } catch (cause) {
        setError(problem(cause))
        if (cause instanceof ApiError && cause.status === 409) {
          try {
            await refresh()
            setError(problem(cause))
          } catch {
            setConflict(true)
          }
        } else if (cause instanceof ApiError && (cause.status === 0 || cause.status >= 500)) {
          setUncertain(true)
          setRetry({
            send: () => request.send(),
            decision,
            applicationId: id,
            version: detail.claim.version,
          })
        }
      }
    })
  }

  if (!account?.roles.some((role) => role === 'reviewer' || role === 'admin'))
    return <p role="alert">当前账号无权访问认领审核。</p>
  const current = detail?.claim.application_id === selected ? detail : null
  const proofIds = current?.evidence.attachment_ids ?? []
  return (
    <div className="grid gap-5 lg:grid-cols-[300px_minmax(0,1fr)]">
      <aside className="rounded-lg border bg-white p-5">
        <h1 className="text-xl font-bold">认领审核</h1>
        <label className="mt-4 block">
          办理状态
          <select
            aria-label="办理状态"
            className="mt-1 block w-full rounded border p-2"
            value={filter}
            disabled={busy}
            onChange={(event) => {
              setFilter(event.target.value as Filter)
              setPage(1)
              choose('')
            }}
          >
            <option value="reviewing">待审核</option>
            <option value="approved">已通过</option>
            <option value="rejected">已驳回</option>
          </select>
        </label>
        {loading ? <p className="mt-4">正在读取队列…</p> : <p className="mt-4">共 {total} 项</p>}
        <ul className="mt-3 space-y-2">
          {list.map((item) => (
            <li key={item.application_id}>
              <button
                type="button"
                disabled={busy}
                className="w-full rounded border p-2 text-left"
                onClick={() => choose(item.application_id)}
              >
                {item.scholar_name}
                <br />
                <small>{item.application_id}</small>
                <br />
                <small>
                  申请人 {item.applicant_id} ·{' '}
                  {item.submitted_at
                    ? new Date(item.submitted_at).toLocaleString('zh-CN')
                    : '未提供提交时间'}
                </small>
              </button>
            </li>
          ))}
        </ul>
        <div className="mt-4 flex gap-2">
          <button type="button" disabled={busy || page <= 1} onClick={() => setPage(page - 1)}>
            上一页
          </button>
          <span>第 {page} 页</span>
          <button
            type="button"
            disabled={busy || page * 20 >= total}
            onClick={() => setPage(page + 1)}
          >
            下一页
          </button>
        </div>
      </aside>
      <section className="min-w-0 rounded-lg border bg-white p-5">
        {error && (
          <p role="alert" className="mb-3 text-red-700">
            {error}
          </p>
        )}
        {notice && (
          <p role="status" className="mb-3 text-green-700">
            {notice}
          </p>
        )}
        {(conflict || uncertain) && (
          <button
            type="button"
            className="mb-3 rounded border p-2"
            onClick={() => void run(refresh)}
          >
            读取最新办理结果
          </button>
        )}
        {retry &&
          !uncertain &&
          !checkingResult &&
          current?.claim.state === 'reviewing' &&
          retry.applicationId === current.claim.application_id &&
          retry.version === current.claim.version && (
            <button
              type="button"
              className="mb-3 ml-2 rounded border p-2"
              onClick={() => void submit(retry.decision, retry)}
            >
              沿用原请求重试
            </button>
          )}
        {!selected ? (
          <p>请选择一项申请。</p>
        ) : !current ? (
          <p>正在读取申请详情…</p>
        ) : (
          <>
            <h2 className="text-lg font-bold">{current.claim.scholar_name}</h2>
            <p>
              申请编号 {current.claim.application_id} · 版本 {current.claim.version}
            </p>
            <p>门户编号 {current.claim.portal_id}</p>
            <p>申请人编号 {current.claim.applicant_id}</p>
            <p>状态 {current.claim.state}</p>
            <h3 className="mt-4 font-semibold">正式声明</h3>
            <p className="whitespace-pre-wrap">{current.statement || '未提供'}</p>
            <h3 className="mt-4 font-semibold">身份依据</h3>
            <p>ORCID：{current.evidence.orcid || '未提供'}</p>
            <p>机构个人主页：{current.evidence.institution_url || '未提供'}</p>
            <p>代表作 DOI：{current.evidence.doi || '未提供'}</p>
            <h3 className="mt-4 font-semibold">证明材料</h3>
            {proofIds.length ? (
              <ul>
                {proofIds.map((id) => (
                  <li key={id}>
                    <button type="button" className="underline" onClick={() => download(id)}>
                      读取证明 {id}
                    </button>
                    {proofs[id] === 'forbidden' && ' · 无权查看'}
                    {proofs[id] === 'missing' && ' · 证明不存在'}
                    {proofs[id] === 'error' && ' · 服务暂不可用'}
                    {proofs[id] === 'ready' && ' · 已读取'}
                  </li>
                ))}
              </ul>
            ) : (
              <p>未上传附件</p>
            )}
            <h3 className="mt-4 font-semibold">办理历史</h3>
            <ol>
              {current.history.map((step, index) => (
                <li key={`${step.at}-${index}`}>
                  {step.state} · {new Date(step.at).toLocaleString('zh-CN')}
                  {step.reason && ` · ${step.reason}`}
                </li>
              ))}
            </ol>
            {current.decision_reason && <p>决定理由：{current.decision_reason}</p>}
            {current.claim.state === 'reviewing' &&
              current.claim.applicant_id !== account.account_id && (
                <div className="mt-5 border-t pt-4">
                  <label>
                    <input
                      type="checkbox"
                      checked={checked}
                      onChange={(event) => setChecked(event.target.checked)}
                    />{' '}
                    已核验证据
                  </label>
                  <label className="mt-3 block">
                    驳回理由
                    <textarea
                      className="mt-1 block w-full rounded border p-2"
                      maxLength={2000}
                      value={reason}
                      onChange={(event) => setReason(event.target.value)}
                    />
                  </label>
                  <div className="mt-3 flex gap-3">
                    <button
                      type="button"
                      disabled={busy || uncertain || conflict}
                      onClick={() => ask('approved')}
                    >
                      批准
                    </button>
                    <button
                      type="button"
                      disabled={busy || uncertain || conflict}
                      onClick={() => ask('rejected')}
                    >
                      驳回
                    </button>
                  </div>
                </div>
              )}
            {current.claim.applicant_id === account.account_id && <p>不能审核自己的申请。</p>}
          </>
        )}
      </section>
      {confirmation && current && (
        <div
          role="dialog"
          aria-modal="true"
          aria-label="确认审核决定"
          className="fixed inset-0 z-50 grid place-items-center bg-black/50"
        >
          <div className="max-w-md rounded bg-white p-6">
            <h2 className="font-bold">确认{confirmation === 'approved' ? '批准' : '驳回'}</h2>
            <p>门户 {current.claim.portal_id}</p>
            <p>申请 {current.claim.application_id}</p>
            <p>版本 {current.claim.version}</p>
            {confirmation === 'rejected' && <p>理由：{reason.trim()}</p>}
            <div className="mt-4 flex gap-3">
              <button type="button" onClick={() => setConfirmation(null)}>
                取消
              </button>
              <button type="button" onClick={() => void submit(confirmation)}>
                确认提交
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  )
}
