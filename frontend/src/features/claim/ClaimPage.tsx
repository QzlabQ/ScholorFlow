import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import { Link, useLocation, useSearchParams } from 'react-router'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import type { createAppClient } from '@/app/api'
import {
  evidenceFrom,
  editable,
  orcid,
  states,
  uuid,
  validInstitutionUrl,
  withdrawable,
  type Claim,
  type Detail,
} from './claim'

type Api = ReturnType<typeof createAppClient>
type Account = components['schemas']['Account']
type Portal = components['schemas']['Portal']
type Material = components['schemas']['Material']
type Form = {
  statement: string
  orcid: string
  institutionUrl: string
  doi: string
  attachments: string[]
  consent: boolean
}
const empty: Form = {
  statement: '',
  orcid: '',
  institutionUrl: '',
  doi: '',
  attachments: [],
  consent: false,
}
const fileTypes = ['application/pdf', 'image/png', 'image/jpeg']
// 会话重新核实时组件会卸载；仅在当前页面进程内暂存未保存的输入，按账号隔离。
const pendingEdits = new Map<string, Form>()
const pendingVersions = new Map<string, { version: number; draftVersion: number }>()
const message = (cause: unknown) =>
  cause instanceof ApiError
    ? `${cause.message} 请求编号 ${cause.requestId}`
    : '操作暂时未完成，请核对进度后重试。'

function fromDetail(detail: Detail): Form {
  const evidence = detail.draft_evidence ?? detail.evidence
  return {
    statement: detail.draft_statement ?? detail.statement,
    orcid: evidence.orcid ?? '',
    institutionUrl: evidence.institution_url ?? '',
    doi: evidence.doi ?? '',
    attachments: evidence.attachment_ids ?? [],
    consent: false,
  }
}

function editKey(accountId: string, applicationId: string) {
  return `${accountId}:${applicationId}`
}

export function ClaimPage({
  api,
  account,
  verify,
}: {
  api: Api
  account: Account | null
  verify: () => Promise<boolean>
}) {
  const location = useLocation()
  const [params, setParams] = useSearchParams()
  const requestedPortal = params.get('portal_id') ?? ''
  const requestedClaim = params.get('application_id') ?? ''
  const [items, setItems] = useState<Claim[]>([])
  const [detail, setDetail] = useState<Detail | null>(null)
  const [portal, setPortal] = useState<Portal | null>(null)
  const [portalInput, setPortalInput] = useState(requestedPortal)
  const [form, setForm] = useState<Form>(empty)
  const [dirty, setDirty] = useState(false)
  const [loading, setLoading] = useState(true)
  const [busy, setBusy] = useState(false)
  const inFlight = useRef(false)
  const [problem, setProblem] = useState('')
  const [uncertain, setUncertain] = useState(false)
  const [notice, setNotice] = useState('')
  const [conflict, setConflict] = useState(false)
  const [material, setMaterial] = useState<Material | null>(null)
  const portalId = detail?.claim.portal_id || (uuid.test(portalInput) ? portalInput : '')
  const visiblePortal = portal?.portal_id === portalId ? portal : null
  const editableDetail = detail && editable(detail.claim.state)
  const selectedKey =
    account && detail ? editKey(account.account_id, detail.claim.application_id) : null
  const pending = selectedKey ? pendingEdits.get(selectedKey) : undefined
  const staleLocalInput = !!(pending && detail && !editable(detail.claim.state))

  const loadDetail = useCallback(
    async (id: string, keepInput = false) => {
      const { data } = await api.get('/claims/{application_id}', { path: { application_id: id } })
      if (account && data.claim.applicant_id !== account.account_id)
        throw new Error('申请人与当前账号不符')
      setDetail(data)
      const pending = account && pendingEdits.get(editKey(account.account_id, id))
      const snapshot = account && pendingVersions.get(editKey(account.account_id, id))
      if (
        pending &&
        snapshot &&
        (snapshot.version !== data.claim.version ||
          snapshot.draftVersion !== (data.draft_version ?? 0))
      )
        setConflict(true)
      if (!keepInput) {
        setForm(pending ?? fromDetail(data))
        setDirty(!!pending)
      }
      setMaterial(null)
      return data
    },
    [api, account],
  )

  const loadList = useCallback(async () => {
    const all: Claim[] = []
    let current = 1
    for (;;) {
      const { data } = await api.get('/claims', {
        query: { applicant_only: true, page: current, page_size: 100 },
      })
      if (account && data.items.some((item) => item.applicant_id !== account.account_id))
        throw new Error('申请列表含有其他账号的申请')
      all.push(...data.items)
      if (!data.has_next) break
      current++
    }
    setItems(all)
    return all
  }, [api, account])

  useEffect(() => {
    if (!account) return
    let active = true
    async function read() {
      try {
        const list = await loadList()
        const id =
          requestedClaim ||
          list.find((item) => item.portal_id === requestedPortal && item.state !== 'withdrawn')
            ?.application_id
        if (id && active) await loadDetail(id)
        else if (active) setDetail(null)
      } catch (cause) {
        if (active) setProblem(message(cause))
      } finally {
        if (active) setLoading(false)
      }
    }
    void read()
    return () => {
      active = false
    }
  }, [account, loadList, loadDetail, requestedClaim, requestedPortal])

  useEffect(() => {
    const id = portalId
    if (!id) return
    let active = true
    api
      .get('/portals/{portal_id}', { path: { portal_id: id } })
      .then(({ data }) => {
        if (active) setPortal(data)
      })
      .catch(() => {
        if (active) setPortal(null)
      })
    return () => {
      active = false
    }
  }, [api, portalId])

  function edit<K extends keyof Form>(key: K, value: Form[K]) {
    const next = { ...form, [key]: value }
    setForm(next)
    if (account && detail) {
      pendingEdits.set(editKey(account.account_id, detail.claim.application_id), next)
      const key = editKey(account.account_id, detail.claim.application_id)
      if (!pendingVersions.has(key))
        pendingVersions.set(key, {
          version: detail.claim.version,
          draftVersion: detail.draft_version ?? 0,
        })
    }
    setDirty(true)
    setNotice('')
  }

  async function refresh(keepInput = false) {
    const list = await loadList()
    const id =
      detail?.claim.application_id ||
      list.find((item) => item.portal_id === portalInput && item.state !== 'withdrawn')
        ?.application_id
    const latest = id ? await loadDetail(id, keepInput || dirty) : null
    if (!id) setDetail(null)
    if (!detail && id) setParams({ application_id: id })
    setConflict(false)
    if (id && account && latest) {
      pendingVersions.set(editKey(account.account_id, id), {
        version: latest.claim.version,
        draftVersion: latest.draft_version ?? 0,
      })
    }
    setUncertain(false)
  }

  async function run(action: () => Promise<void>) {
    if (inFlight.current) return
    inFlight.current = true
    setBusy(true)
    setProblem('')
    setNotice('')
    try {
      await action()
    } catch (cause) {
      if (cause instanceof ApiError && cause.status === 409) setConflict(true)
      if (cause instanceof ApiError && (cause.status === 0 || cause.status >= 500))
        setUncertain(true)
      setProblem(message(cause))
    } finally {
      inFlight.current = false
      setBusy(false)
    }
  }

  function select(id: string) {
    if (
      detail &&
      dirty &&
      id !== detail.claim.application_id &&
      !window.confirm('当前材料尚未保存。切换申请后仍会保留本次输入，是否继续？')
    )
      return
    setProblem('')
    setNotice('')
    setConflict(false)
    setUncertain(false)
    setMaterial(null)
    setParams(id ? { application_id: id } : {})
  }

  function discardLocalInput() {
    if (selectedKey) {
      pendingEdits.delete(selectedKey)
      pendingVersions.delete(selectedKey)
    }
    if (detail) setForm(fromDetail(detail))
    setDirty(false)
  }

  function create() {
    void run(async () => {
      if (!uuid.test(portalInput)) {
        setProblem('请输入有效的门户编号。')
        return
      }
      if (!(await verify())) return
      const existing = items.find(
        (item) => item.portal_id === portalInput && item.state !== 'withdrawn',
      )
      if (existing) {
        select(existing.application_id)
        return
      }
      if (!visiblePortal || visiblePortal.portal_id !== portalInput) {
        setProblem('请先核对目标门户。')
        return
      }
      if (visiblePortal.claimed) {
        setProblem('该门户已有管理者，请从门户详情提交归属申诉。')
        return
      }
      const { data } = await api
        .prepare('post', '/claims', { body: { portal_id: portalInput } })
        .send()
      setParams({ application_id: data.application_id })
      await loadList()
      await loadDetail(data.application_id)
      setNotice(`草稿已建立，申请编号 ${data.application_id}`)
    })
  }

  function save() {
    if (!detail || conflict) return
    void run(async () => {
      if (!(await verify())) return
      const id = detail.claim.application_id
      await api
        .prepare('patch', '/claims/{application_id}', {
          path: { application_id: id },
          body: {
            expected_version: detail.claim.version,
            expected_draft_version: detail.draft_version ?? 0,
            statement: form.statement,
            evidence: evidenceFrom(form),
          },
        })
        .send()
      if (account) {
        pendingEdits.delete(editKey(account.account_id, id))
        pendingVersions.delete(editKey(account.account_id, id))
      }
      await loadDetail(id)
      await loadList()
      setNotice('草稿已保存。')
    })
  }

  function upload(file: File | undefined) {
    if (!detail || !file) return
    void run(async () => {
      if (!fileTypes.includes(file.type)) {
        setProblem('证明仅支持 PDF、PNG 或 JPEG。')
        return
      }
      if (file.size > 10 * 1024 * 1024) {
        setProblem('单份证明不能超过 10 MiB。')
        return
      }
      if (form.attachments.length >= 5) {
        setProblem('最多上传五份证明。')
        return
      }
      if (!(await verify())) return
      const { data } = await api
        .prepare('post', '/claims/{application_id}/attachments', {
          path: { application_id: detail.claim.application_id },
          body: { file },
        })
        .send()
      edit('attachments', [...form.attachments, data.attachment_id])
      setNotice('证明已上传，请保存草稿或正式提交。')
    })
  }

  function submit(event: FormEvent) {
    event.preventDefault()
    if (!detail || conflict) return
    void run(async () => {
      if (!form.statement.trim()) {
        setProblem('请填写申请说明。')
        return
      }
      if (form.orcid.trim() && !orcid.test(form.orcid.trim())) {
        setProblem('ORCID 格式不正确。')
        return
      }
      if (form.institutionUrl.trim() && !validInstitutionUrl(form.institutionUrl.trim())) {
        setProblem('机构个人主页须为有效的 HTTP 或 HTTPS 地址。')
        return
      }
      if (!form.orcid.trim() && !form.institutionUrl.trim()) {
        setProblem('请提供 ORCID 或机构个人主页。')
        return
      }
      if (!form.consent) {
        setProblem('请确认材料真实。')
        return
      }
      if (!(await verify())) return
      const id = detail.claim.application_id
      const evidence = evidenceFrom(form)
      const verifiedEvidence = form.orcid.trim()
        ? { ...evidence, orcid: form.orcid.trim() }
        : { ...evidence, institution_url: form.institutionUrl.trim() }
      const { data } = await api
        .prepare('post', '/claims/{application_id}/submissions', {
          path: { application_id: id },
          body: {
            expected_version: detail.claim.version,
            expected_draft_version: detail.draft_version ?? 0,
            statement: form.statement.trim(),
            evidence: verifiedEvidence,
            consent: true,
          },
        })
        .send()
      if (account) {
        pendingEdits.delete(editKey(account.account_id, id))
        pendingVersions.delete(editKey(account.account_id, id))
      }
      await loadDetail(id)
      await loadList()
      setNotice(`申请已受理，编号 ${data.application_id}，材料版本 ${data.material_version}。`)
    })
  }

  function withdraw() {
    if (!detail || conflict) return
    void run(async () => {
      if (!(await verify())) return
      const id = detail.claim.application_id
      await api
        .prepare('post', '/claims/{application_id}/withdrawals', {
          path: { application_id: id },
          body: { expected_version: detail.claim.version },
        })
        .send()
      if (account) {
        pendingEdits.delete(editKey(account.account_id, id))
        pendingVersions.delete(editKey(account.account_id, id))
      }
      await loadDetail(id)
      await loadList()
      setNotice('申请已撤回。')
    })
  }

  function showMaterial(version: number) {
    if (!detail) return
    void run(async () => {
      const { data } = await api.get('/claims/{application_id}/submissions/{material_version}', {
        path: { application_id: detail.claim.application_id, material_version: version },
      })
      setMaterial(data)
    })
  }

  function download(id: string) {
    if (!detail) return
    void run(async () => {
      const { data } = await api.get('/claims/{application_id}/attachments/{attachment_id}', {
        path: { application_id: detail.claim.application_id, attachment_id: id },
      })
      const blob = data instanceof Blob ? data : new Blob([data])
      const href = URL.createObjectURL(blob)
      const link = document.createElement('a')
      link.href = href
      link.download = 'claim-proof'
      link.click()
      window.setTimeout(() => URL.revokeObjectURL(href), 1000)
    })
  }

  if (!account)
    return (
      <section className="rounded-lg border bg-white p-8">
        <h1 className="text-2xl font-semibold">认领申请</h1>
        <p className="my-4">请先登录，再选择本人门户并提交证明。</p>
        <Link
          className="text-primary underline"
          to="/login"
          state={{ from: location.pathname + location.search + location.hash }}
        >
          前往登录
        </Link>
      </section>
    )
  return (
    <div className="grid gap-6 lg:grid-cols-[260px_minmax(0,1fr)]">
      <aside className="rounded-lg border bg-white p-5">
        <h1 className="text-2xl font-semibold">认领申请</h1>
        <p className="mt-2 text-sm text-muted">当前账号：{account.login_name}</p>
        <button type="button" className="mt-5 rounded border px-3 py-2" onClick={() => select('')}>
          新建申请
        </button>
        <h2 className="mt-6 font-semibold">我的申请</h2>
        {loading ? (
          <p>正在读取申请…</p>
        ) : items.length === 0 ? (
          <p className="mt-2 text-sm text-muted">暂无申请</p>
        ) : (
          <ul className="mt-2 space-y-2">
            {items.map((item) => (
              <li key={item.application_id}>
                <button
                  type="button"
                  className="w-full rounded border px-3 py-2 text-left hover:bg-blue-50"
                  onClick={() => select(item.application_id)}
                >
                  <strong>{item.scholar_name}</strong>
                  <span className="ml-2 text-sm">{states[item.state]}</span>
                  <br />
                  <small className="break-all text-muted">{item.application_id}</small>
                </button>
              </li>
            ))}
          </ul>
        )}
      </aside>
      <section className="min-w-0 rounded-lg border bg-white p-5 md:p-8">
        {problem && (
          <div role="alert" className="mb-4 rounded border border-red-300 bg-red-50 p-3">
            {problem}
          </div>
        )}
        {notice && (
          <div role="status" className="mb-4 rounded border border-green-300 bg-green-50 p-3">
            {notice}
          </div>
        )}
        {staleLocalInput && (
          <div role="alert" className="mb-4 rounded border border-amber-300 bg-amber-50 p-3">
            服务端已进入{states[detail!.claim.state]}，本地未保存的内容不会覆盖正式材料。
            <button type="button" className="ml-3 underline" onClick={discardLocalInput}>
              放弃本地输入
            </button>
          </div>
        )}
        {(conflict || uncertain) && (
          <button
            type="button"
            className="mb-4 rounded border px-3 py-2"
            onClick={() => void run(() => refresh(true))}
          >
            {conflict ? '读取最新版本并保留输入' : '核对操作结果并保留输入'}
          </button>
        )}
        {!detail ? (
          <>
            <h2 className="text-xl font-semibold">选择目标门户</h2>
            <label className="mt-4 block">
              门户编号
              <input
                className="mt-1 block w-full rounded border p-2"
                value={portalInput}
                onChange={(event) => setPortalInput(event.target.value.trim())}
              />
            </label>
            {visiblePortal && visiblePortal.portal_id === portalInput && (
              <div className="mt-4 rounded bg-slate-50 p-4">
                <p>学者：{visiblePortal.scholar.name}</p>
                <p>
                  机构：
                  {visiblePortal.scholar.institutions.map((item) => item.name).join('、') ||
                    '未提供'}
                </p>
                <p>研究领域：{visiblePortal.scholar.research_area || '未提供'}</p>
                <p>归属：{visiblePortal.claimed ? '已有管理者' : '可申请'}</p>
              </div>
            )}
            <button
              type="button"
              disabled={busy || uncertain || conflict || !visiblePortal || visiblePortal.claimed}
              className="mt-4 rounded bg-primary px-4 py-2 text-white disabled:opacity-50"
              onClick={create}
            >
              建立认领草稿
            </button>
            {visiblePortal?.claimed && (
              <p className="mt-3">
                如有归属争议，请从
                <Link
                  className="text-primary underline"
                  to={`/scholars/${visiblePortal.portal_id}`}
                >
                  门户详情
                </Link>
                提交申诉。
              </p>
            )}
            <button
              type="button"
              className="mt-4 ml-3 rounded border px-3 py-2"
              onClick={() => void run(() => refresh())}
            >
              {uncertain ? '核对操作结果' : '核对已有申请'}
            </button>
          </>
        ) : (
          <>
            <div className="flex flex-wrap items-start justify-between gap-3">
              <div>
                <h2 className="text-xl font-semibold">{detail.claim.scholar_name}的认领申请</h2>
                <p className="mt-1 break-all text-sm text-muted">
                  申请编号：{detail.claim.application_id}
                </p>
              </div>
              <span className="rounded bg-blue-50 px-3 py-1">{states[detail.claim.state]}</span>
            </div>
            <dl className="mt-5 grid gap-2 rounded bg-slate-50 p-4 text-sm sm:grid-cols-2">
              <div>
                <dt>目标门户</dt>
                <dd className="break-all">{detail.claim.portal_id}</dd>
              </div>
              <div>
                <dt>当前账号</dt>
                <dd>{account.login_name}</dd>
              </div>
              <div>
                <dt>申请版本</dt>
                <dd>{detail.claim.version}</dd>
              </div>
              <div>
                <dt>草稿版本 / 材料版本</dt>
                <dd>
                  {detail.draft_version ?? 0} / {detail.claim.material_version}
                </dd>
              </div>
              <div>
                <dt>更新时间</dt>
                <dd>{detail.claim.updated_at}</dd>
              </div>
              <div>
                <dt>受理时间</dt>
                <dd>{detail.claim.submitted_at || '尚未受理'}</dd>
              </div>
            </dl>
            {detail.decision_reason && (
              <p className="mt-4 rounded border border-amber-300 bg-amber-50 p-3">
                {detail.claim.state === 'rejected' ? '驳回原因' : '审核说明'}：
                {detail.decision_reason}
              </p>
            )}
            {editableDetail ? (
              <form className="mt-6 space-y-4" onSubmit={submit}>
                <h3 className="font-semibold">
                  {detail.claim.state === 'rejected' ? '补交材料' : '填写材料'}
                </h3>
                <label className="block">
                  申请说明
                  <textarea
                    className="mt-1 block min-h-28 w-full rounded border p-2"
                    maxLength={2000}
                    value={form.statement}
                    onChange={(event) => edit('statement', event.target.value)}
                  />
                </label>
                <div className="grid gap-4 sm:grid-cols-2">
                  <label className="block">
                    ORCID
                    <input
                      className="mt-1 block w-full rounded border p-2"
                      value={form.orcid}
                      onChange={(event) => edit('orcid', event.target.value)}
                      aria-invalid={!!form.orcid && !orcid.test(form.orcid)}
                    />
                    {form.orcid && !orcid.test(form.orcid) && (
                      <small className="text-red-700">格式示例：0000-0000-0000-000X</small>
                    )}
                  </label>
                  <label className="block">
                    机构个人主页
                    <input
                      className="mt-1 block w-full rounded border p-2"
                      type="url"
                      value={form.institutionUrl}
                      onChange={(event) => edit('institutionUrl', event.target.value)}
                    />
                  </label>
                </div>
                <label className="block">
                  代表作 DOI（辅助材料）
                  <input
                    className="mt-1 block w-full rounded border p-2"
                    maxLength={200}
                    value={form.doi}
                    onChange={(event) => edit('doi', event.target.value)}
                  />
                </label>
                <label className="block">
                  上传证明（PDF、PNG、JPEG，每份不超过 10 MiB）
                  <input
                    className="mt-1 block"
                    type="file"
                    accept=".pdf,.png,.jpg,.jpeg"
                    disabled={busy || form.attachments.length >= 5}
                    onChange={(event) => {
                      upload(event.target.files?.[0])
                      event.target.value = ''
                    }}
                  />
                </label>
                {form.attachments.length > 0 && (
                  <ul className="text-sm">
                    {form.attachments.map((id) => (
                      <li key={id} className="break-all">
                        证明 {id}{' '}
                        <button
                          type="button"
                          className="text-primary underline"
                          onClick={() =>
                            edit(
                              'attachments',
                              form.attachments.filter((item) => item !== id),
                            )
                          }
                        >
                          从本次材料移除
                        </button>
                      </li>
                    ))}
                  </ul>
                )}
                <label className="flex gap-2">
                  <input
                    type="checkbox"
                    checked={form.consent}
                    onChange={(event) => edit('consent', event.target.checked)}
                  />
                  我确认提交的材料真实，并同意人工核验。
                </label>
                <div className="flex flex-wrap gap-3">
                  <button
                    type="button"
                    disabled={busy || uncertain || conflict || !dirty}
                    className="rounded border px-4 py-2 disabled:opacity-50"
                    onClick={save}
                  >
                    保存草稿
                  </button>
                  <button
                    type="submit"
                    disabled={busy || uncertain || conflict}
                    className="rounded bg-primary px-4 py-2 text-white disabled:opacity-50"
                  >
                    确认并提交申请
                  </button>
                </div>
              </form>
            ) : (
              <div className="mt-6 rounded bg-slate-50 p-4">
                <h3 className="font-semibold">已提交材料</h3>
                <p className="mt-2 whitespace-pre-wrap">{detail.statement}</p>
              </div>
            )}
            {withdrawable(detail.claim.state) && (
              <button
                type="button"
                disabled={busy || uncertain || conflict}
                className="mt-5 rounded border border-red-300 px-4 py-2 text-red-700 disabled:opacity-50"
                onClick={withdraw}
              >
                {detail.claim.state === 'draft' ? '放弃草稿' : '撤回申请'}
              </button>
            )}
            <div className="mt-8 border-t pt-5">
              <h3 className="font-semibold">办理进度</h3>
              <ol className="mt-3 space-y-2">
                {detail.history.map((step, index) => (
                  <li key={`${step.at}-${index}`}>
                    <strong>{states[step.state]}</strong> · {step.at}
                    {step.reason && <p>{step.reason}</p>}
                  </li>
                ))}
              </ol>
              {detail.claim.submitted_at && (
                <div className="mt-5">
                  <h4 className="font-semibold">正式材料历史</h4>
                  <div className="mt-2 flex flex-wrap gap-2">
                    {Array.from({ length: detail.claim.material_version }, (_, index) => (
                      <button
                        type="button"
                        key={index}
                        className="rounded border px-3 py-1"
                        onClick={() => showMaterial(index + 1)}
                      >
                        查看第 {index + 1} 版
                      </button>
                    ))}
                  </div>
                </div>
              )}
              {material && (
                <div className="mt-4 rounded bg-slate-50 p-4">
                  <p>
                    第 {material.material_version} 版 · {material.submitted_at}
                  </p>
                  <p className="mt-2 whitespace-pre-wrap">{material.statement}</p>
                  {material.evidence.attachment_ids?.map((id) => (
                    <button
                      type="button"
                      key={id}
                      className="mt-2 mr-3 text-primary underline"
                      onClick={() => download(id)}
                    >
                      下载证明 {id}
                    </button>
                  ))}
                </div>
              )}
            </div>
            <button
              type="button"
              className="mt-5 rounded border px-3 py-2"
              onClick={() => void run(() => refresh())}
            >
              刷新进度
            </button>
          </>
        )}
      </section>
    </div>
  )
}
