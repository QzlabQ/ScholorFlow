import { useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ApiError } from '@/api/client'
import { Button, Card, Input, ConfirmDialog } from '@/components/ui'
import { errorText, uuid } from '../corrections'
import {
  fields,
  labels,
  nullable,
  validate,
  type Access,
  type Detail,
  type Decision,
  type Draft,
  type Change,
} from '../review'

const actions = { processing: '受理', accepted: '采纳', rejected: '驳回', draft: '保存修订草案' }
type Action = keyof typeof actions
type Props = Access & {
  item: Detail
  blocked: boolean
  setBusy: (b: boolean) => void
  reload: () => void
}

export function ReviewForm({ api, verify, item, blocked, setBusy, reload }: Props) {
  const [reason, setReason] = useState('')
  const [changes, edit] = useState<Change[]>([])
  const [ref, setRef] = useState('')
  const [lookup, setLookup] = useState('')
  const [error, setError] = useState('')
  const [confirm, ask] = useState<Action>()
  const [retry, setRetry] = useState<Action>()
  const pending = useRef<(() => Promise<void>) | null>(null)
  const id = item.correction_id
  const path = { correction_id: id }
  const version = item.expected_version
  const draft = useQuery({
    queryKey: ['revision', id, ref],
    enabled: !!ref,
    retry: false,
    gcTime: 0,
    queryFn: async ({ signal }) => {
      const { data } = await api.get('/corrections/{correction_id}/revisions/{resolution_ref}', {
        path: { correction_id: id, resolution_ref: ref },
        signal,
      })
      const { revision, proposed } = data
      if (
        revision.correction_id !== id ||
        revision.resolution_ref !== ref ||
        revision.expected_version !== version ||
        proposed.expected_version !== version
      )
        throw new Error('草案不匹配')
      return proposed
    },
  })
  function prepare(action: Action) {
    const common = { reason: reason.trim(), expected_version: version }
    if (action === 'draft') {
      const body: Draft = { ...common, changes }
      const request = api.prepare('post', '/corrections/{correction_id}/revisions', { path, body })
      return async () => {
        const { data } = await request.send()
        if (data.correction_id !== id || data.expected_version !== version)
          throw new Error('草案不匹配')
        setLookup(data.resolution_ref)
        setRef(data.resolution_ref)
      }
    }
    if (item.state !== 'processing' && item.state !== 'submitted') throw new Error('申请已办结')
    const body: Decision = {
      ...common,
      expected_state: item.state,
      decision: action,
      ...(action === 'accepted' && { resolution_ref: ref }),
    }
    const request = api.prepare('post', '/corrections/{correction_id}/decisions', { path, body })
    return async () => {
      const { data } = await request.send()
      if (data.correction_id !== id || data.state !== action) throw new Error('回执不符')
      setReason('')
      reload()
    }
  }
  async function submit(action: Action) {
    ask(undefined)
    setBusy(true)
    setError('')
    try {
      if (!(await verify())) throw new Error('身份变化')
      pending.current ??= prepare(action)
      await pending.current()
      pending.current = null
      setRetry(undefined)
    } catch (e) {
      const transient = e instanceof ApiError && (e.status === 0 || e.status >= 500)
      if (!transient) pending.current = null
      setRetry(transient ? action : undefined)
      const conflict = e instanceof ApiError && e.status === 409
      setError(
        errorText(e) +
          (conflict
            ? ' 已保留修改意见，请重新核对状态与版本。' +
              (e.currentVersion ? '服务端当前版本 ' + e.currentVersion : '')
            : ''),
      )
    } finally {
      setBusy(false)
    }
  }
  function request(action: Action) {
    const problem = !reason.trim()
      ? '请填写办理意见。'
      : action === 'draft'
        ? validate(changes)
        : ''
    setError(problem ?? '')
    if (!problem) ask(action)
  }
  const active = item.state === 'submitted' || item.state === 'processing'
  return (
    <Card title={active ? '办理意见与修订' : '修订记录核对'}>
      {active && (
        <fieldset disabled={blocked || !!retry} className="grid gap-4">
          <label className="grid gap-2">
            办理意见
            <textarea
              className="rounded border border-line p-3"
              rows={3}
              maxLength={2000}
              value={reason}
              onChange={(e) => setReason(e.target.value)}
            />
          </label>
          {item.state === 'submitted' ? (
            <div>
              <Button onClick={() => request('processing')}>受理</Button>
            </div>
          ) : (
            <>
              {!ref && (
                <div className="grid gap-3">
                  <p className="text-sm text-muted">
                    选择需要修订的字段，逐项填写新值和依据。门户管理权须先完成人工身份复核。
                  </p>
                  {fields[item.target_type].map((property) => {
                    const row = changes.find((c) => c.property === property)
                    const rest = changes.filter((c) => c.property !== property)
                    function update(change: Partial<Change>) {
                      edit([
                        ...rest,
                        {
                          property,
                          new_value: property === 'visibility' ? 'private' : '',
                          evidence_url: item.evidence_url,
                          ...row,
                          ...change,
                        },
                      ])
                    }
                    return (
                      <div key={property} className="grid gap-2 border-b border-line pb-3">
                        <label>
                          <input
                            type="checkbox"
                            checked={!!row}
                            onChange={(e) => (e.target.checked ? update({}) : edit(rest))}
                          />{' '}
                          修订{labels[property]}
                        </label>
                        {row && (
                          <>
                            {property === 'visibility' ? (
                              <label>
                                新公开范围{' '}
                                <select
                                  value={row.new_value ?? ''}
                                  onChange={(e) => update({ new_value: e.target.value })}
                                >
                                  <option value="private">不公开</option>
                                  <option value="public">公开</option>
                                </select>
                              </label>
                            ) : (
                              <Input
                                label={labels[property] + '新值'}
                                maxLength={500}
                                disabled={row.new_value === null}
                                value={row.new_value ?? ''}
                                onChange={(e) => update({ new_value: e.target.value })}
                              />
                            )}
                            {nullable.has(property) && (
                              <label>
                                <input
                                  type="checkbox"
                                  checked={row.new_value === null}
                                  onChange={(e) =>
                                    update({ new_value: e.target.checked ? null : '' })
                                  }
                                />{' '}
                                清空{labels[property]}
                              </label>
                            )}
                            <Input
                              label={labels[property] + '证据网址'}
                              value={row.evidence_url}
                              onChange={(e) => update({ evidence_url: e.target.value })}
                            />
                          </>
                        )}
                      </div>
                    )
                  })}
                  <div>
                    <Button onClick={() => request('draft')}>保存修订草案</Button>
                  </div>
                </div>
              )}
              <div>
                <Button variant="danger" onClick={() => request('rejected')}>
                  驳回
                </Button>
              </div>
            </>
          )}
        </fieldset>
      )}
      {item.state !== 'submitted' && (
        <fieldset disabled={blocked || !!retry} className="grid gap-3 mt-5">
          <Input
            label="修订编号"
            value={lookup}
            onChange={(e) => {
              setLookup(e.target.value)
              setRef('')
            }}
          />
          <div>
            <Button
              variant="secondary"
              disabled={!uuid.test(lookup)}
              onClick={() => (ref ? void draft.refetch() : setRef(lookup.toLowerCase()))}
            >
              读取草案
            </Button>
          </div>
          {ref && (
            <>
              {draft.isFetching ? (
                <p>正在核对草案…</p>
              ) : draft.error ? (
                <p role="alert">
                  草案读取失败，请核对申请、版本与修订编号。{errorText(draft.error)}
                </p>
              ) : (
                draft.data && (
                  <div className="grid gap-2 bg-primary-soft p-4">
                    <h3 className="font-bold">已存草案 · 版本 {draft.data.expected_version}</h3>
                    <p>{draft.data.reason}</p>
                    {draft.data.changes.map((c) => (
                      <p key={c.property}>
                        {labels[c.property]} → {c.new_value ?? '清空'} · 依据 {c.evidence_url}
                      </p>
                    ))}
                    {item.state === 'processing' && (
                      <div>
                        <Button onClick={() => request('accepted')}>采纳</Button>
                      </div>
                    )}
                  </div>
                )
              )}
              {active && (
                <div>
                  <Button
                    variant="secondary"
                    onClick={() => {
                      setRef('')
                      setLookup('')
                    }}
                  >
                    返回编辑
                  </Button>
                </div>
              )}
            </>
          )}
        </fieldset>
      )}
      {error && (
        <p className="mt-3 text-danger" role="alert">
          {error}
        </p>
      )}
      {retry && (
        <Button disabled={blocked} onClick={() => void submit(retry)}>
          重试原请求
        </Button>
      )}
      <ConfirmDialog
        open={!!confirm}
        title={'确认' + (confirm ? actions[confirm] : '')}
        description={
          '申请 ' +
          id +
          '，版本 ' +
          version +
          '。' +
          (confirm === 'accepted'
            ? '采纳将修改正式资料，请确认已核实证据与身份。草案 ' + ref
            : reason)
        }
        confirmLabel="确认提交"
        onCancel={() => ask(undefined)}
        onConfirm={() => {
          if (confirm && !blocked) void submit(confirm)
        }}
      />
    </Card>
  )
}
