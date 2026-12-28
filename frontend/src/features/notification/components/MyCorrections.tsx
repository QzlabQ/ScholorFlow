import { Fragment, useCallback, useEffect, useState } from 'react'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import { Button, ErrorState, LoadingState, Pagination, StatusBadge } from '@/components/ui'
import {
  type CorrectionApi,
  type CorrectionState,
  errorText,
  issueNames,
  stateNames,
  targetNames,
  validEvidence,
} from '../corrections'

type Page = components['schemas']['CorrectionPage']
type Item = Page['items'][number]
type Props = { api: CorrectionApi; verify: () => Promise<boolean> }

const tones = {
  submitted: 'neutral',
  processing: 'info',
  accepted: 'success',
  rejected: 'danger',
} as const

// 筛选、翻页或改选时立即隐藏上一份资料，迟到的响应不能覆盖当前选择。
function useRead<T>(verify: Props['verify'], read: (signal: AbortSignal) => Promise<T>) {
  const [result, setResult] = useState<{ read: typeof read; data?: T; error?: string }>()
  const [attempt, setAttempt] = useState(0)
  useEffect(() => {
    const controller = new AbortController()
    const { signal } = controller
    async function load() {
      try {
        if (!(await verify())) throw new Error('身份未确认')
        if (signal.aborted) return
        const data = await read(signal)
        if (!signal.aborted) setResult({ read, data })
      } catch (error) {
        if (!signal.aborted) setResult({ read, error: errorText(error) })
      }
    }
    void load()
    return () => controller.abort()
  }, [read, attempt, verify])

  function retry() {
    setResult(undefined)
    setAttempt((n) => n + 1)
  }
  return { ...(result?.read === read ? result : {}), retry }
}

function Detail({ api, verify, item }: Props & { item: Item }) {
  const read = useCallback(
    async (signal: AbortSignal) => {
      const { data } = await api.get('/corrections/{correction_id}', {
        path: { correction_id: item.correction_id },
        signal,
      })
      if (
        data.correction_id !== item.correction_id ||
        data.target_id !== item.target_id ||
        data.target_type !== item.target_type ||
        data.expected_version !== item.expected_version
      )
        throw new ApiError(200, 'INVALID_RESPONSE', data.request_id)
      return data
    },
    [api, item],
  )
  const { data, error, retry } = useRead(verify, read)
  if (error) return <ErrorState message={error} onRetry={retry} />
  if (!data) return <LoadingState label="正在读取申请详情" />
  return (
    <dl className="grid grid-cols-[5rem_1fr] gap-x-4 gap-y-3 py-2 [&_dt]:text-muted">
      <dt>最新进度</dt>
      <dd>{stateNames[data.state]}</dd>
      <dt>涉及对象</dt>
      <dd>
        {targetNames[data.target_type]} <span className="font-mono">{data.target_id}</span>（第{' '}
        {data.expected_version} 版）
      </dd>
      <dt>问题说明</dt>
      <dd className="whitespace-pre-wrap">{data.reason}</dd>
      <dt>证据网址</dt>
      <dd>
        {validEvidence(data.evidence_url) ? (
          <a
            className="text-primary hover:underline"
            href={data.evidence_url}
            target="_blank"
            rel="noopener noreferrer"
          >
            {data.evidence_url}
          </a>
        ) : (
          '此网址无法安全展示。'
        )}
      </dd>
      {data.decision_reason && (
        <>
          <dt>决定理由</dt>
          <dd className="whitespace-pre-wrap">{data.decision_reason}</dd>
        </>
      )}
    </dl>
  )
}

function Applications({ api, verify, items }: Props & { items: Item[] }) {
  const [selected, setSelected] = useState<string>()
  return (
    <table className="w-full text-left text-sm [&_td]:px-5 [&_td]:py-4" aria-label="我的申请">
      <thead className="border-y border-line bg-[#fafafa] text-xs text-muted [&_th]:px-5 [&_th]:py-3">
        <tr>
          {['回执号', '申请对象', '问题类别', '提交时间', '办理状态', '操作'].map((label) => (
            <th scope="col" key={label}>
              {label}
            </th>
          ))}
        </tr>
      </thead>
      <tbody className="divide-y divide-(--line)">
        {items.map((item) => {
          const open = selected === item.correction_id
          const issue = Object.hasOwn(issueNames, item.issue_type)
            ? issueNames[item.issue_type as keyof typeof issueNames]
            : issueNames.other
          return (
            <Fragment key={item.correction_id}>
              <tr className="hover:bg-[#fafafa]">
                <td className="font-mono text-xs">{item.receipt_no}</td>
                <td>{targetNames[item.target_type]}</td>
                <td>{issue}</td>
                <td>
                  <time dateTime={item.created_at}>
                    {new Date(item.created_at).toLocaleString('zh-CN', { hour12: false })}
                  </time>
                </td>
                <td>
                  <StatusBadge label={stateNames[item.state]} tone={tones[item.state]} />
                </td>
                <td>
                  <button
                    type="button"
                    className="text-primary hover:underline"
                    aria-expanded={open}
                    onClick={() => setSelected(open ? undefined : item.correction_id)}
                  >
                    {open ? '收起详情' : '查看详情'}
                  </button>
                </td>
              </tr>
              {open && (
                <tr className="bg-[#fafafa]">
                  <td colSpan={6}>
                    <Detail api={api} verify={verify} item={item} />
                  </td>
                </tr>
              )}
            </Fragment>
          )
        })}
      </tbody>
    </table>
  )
}

export function MyCorrections({ api, verify }: Props) {
  const [state, setState] = useState<CorrectionState | ''>('')
  const [page, setPage] = useState(1)
  const read = useCallback(
    async (signal: AbortSignal) => {
      const { data } = await api.get('/corrections', {
        query: { reporter_only: true, ...(state && { state }), page, page_size: 10 },
        signal,
      })
      if (data.page !== page || (state && data.items.some((item) => item.state !== state)))
        throw new ApiError(200, 'INVALID_RESPONSE', data.request_id)
      return data
    },
    [api, page, state],
  )
  const { data, error, retry } = useRead(verify, read)
  const offset = data ? (page - 1) * data.page_size : 0
  return (
    <section className="overflow-hidden rounded-xl border border-line bg-white">
      <div className="flex items-center gap-3 px-5 py-5">
        <h2 className="mr-auto text-lg font-bold text-ink">申请进度</h2>
        <select
          aria-label="办理状态"
          className="h-9 rounded-md border border-line px-3"
          value={state}
          onChange={(event) => {
            setState(event.target.value as CorrectionState | '')
            setPage(1)
          }}
        >
          <option value="">全部状态</option>
          {Object.entries(stateNames).map(([value, label]) => (
            <option key={value} value={value}>
              {label}
            </option>
          ))}
        </select>
        <Button className="bg-[#111]! hover:bg-[#27272a]!" onClick={retry}>
          刷新
        </Button>
      </div>
      {error ? (
        <ErrorState message={error} onRetry={retry} />
      ) : !data ? (
        <LoadingState label="正在读取申请" />
      ) : (
        <>
          {data.items.length ? (
            <Applications api={api} verify={verify} items={data.items} />
          ) : (
            <p className="border-t border-line py-12 text-center text-muted" role="status">
              {state || page > 1 ? '当前条件下没有申请。' : '你还没有提交纠错或申诉。'}
            </p>
          )}
          {(data.total > 0 || page > 1) && (
            <div className="flex items-center justify-between border-t border-line px-5 py-4">
              <span className="text-sm text-muted">
                {data.items.length > 0 && (
                  <>
                    第 {offset + 1}
                    {data.items.length > 1 && `–${offset + data.items.length}`} 条，
                  </>
                )}
                共 {data.total} 条申请
              </span>
              <Pagination
                page={page}
                pageCount={Math.max(page, Math.ceil(data.total / data.page_size))}
                onPageChange={setPage}
              />
            </div>
          )}
        </>
      )}
    </section>
  )
}
