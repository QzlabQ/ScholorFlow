import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Button, Card, ErrorState, LoadingState } from '@/components/ui'
import { errorText, issueNames, stateNames, targetNames, validEvidence } from '../corrections'
import { currentRecord, type Access, type Detail } from '../review'
import { ReviewForm } from './ReviewForm'

export function CorrectionCase({ id, back, ...access }: Access & { id: string; back: () => void }) {
  const [busy, setBusy] = useState(false)
  const detail = useQuery({
    queryKey: ['admin-case', id],
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: async ({ signal }) => {
      const { data } = await access.api.get('/corrections/{correction_id}', {
        path: { correction_id: id },
        signal,
      })
      if (data.correction_id !== id) throw new Error('申请编号不符')
      return data
    },
  })
  return (
    <div className="grid gap-4 wrap-anywhere">
      <div>
        <Button disabled={busy} onClick={back} variant="secondary">
          返回办理队列
        </Button>
      </div>
      {detail.error && (
        <ErrorState message={errorText(detail.error)} onRetry={() => void detail.refetch()} />
      )}
      {detail.data ? (
        <CaseContent
          {...access}
          item={detail.data}
          busy={busy || detail.isFetching || !!detail.error}
          setBusy={setBusy}
          reload={async () => {
            const result = await detail.refetch()
            return result.error ? undefined : result.data
          }}
        />
      ) : (
        !detail.error && <LoadingState label="正在读取原始申请" />
      )}
    </div>
  )
}

function CaseContent({
  item,
  busy,
  setBusy,
  reload,
  ...access
}: Access & {
  item: Detail
  busy: boolean
  setBusy: (b: boolean) => void
  reload: () => Promise<Detail | undefined>
}) {
  const record = useQuery({
    queryKey: ['correction-target', item.correction_id, item.state],
    gcTime: 0,
    retry: false,
    queryFn: ({ signal }) => currentRecord(access.api, item, signal),
  })
  const current = record.data
  const changed = current && current.version !== item.expected_version
  const active = item.state === 'submitted' || item.state === 'processing'
  return (
    <>
      <div className="grid gap-4 xl:grid-cols-2">
        <Card title={'原始申请 · ' + stateNames[item.state]}>
          <div className="grid gap-2">
            <p>
              {targetNames[item.target_type]} ·{' '}
              {Object.entries(issueNames).find(([key]) => key === item.issue_type)?.[1] ??
                item.issue_type}{' '}
              · 提交时版本 {item.expected_version}
            </p>
            <p className="text-sm text-muted">对象 {item.target_id}</p>
            <p className="text-sm text-muted">
              申请 {item.correction_id} · {new Date(item.created_at).toLocaleString()}
            </p>
            <p className="whitespace-pre-wrap">{item.reason}</p>
            {validEvidence(item.evidence_url) ? (
              <a
                className="text-primary underline"
                rel="noreferrer"
                target="_blank"
                href={item.evidence_url}
              >
                原始证据 · {item.evidence_url}
              </a>
            ) : (
              <p>证据网址不可用</p>
            )}
            {item.decision_reason && <p>办理意见 · {item.decision_reason}</p>}
          </div>
        </Card>
        <Card title="正式资料">
          {record.isPending ? (
            <LoadingState label="正在核对版本" />
          ) : record.error ? (
            <ErrorState message={errorText(record.error)} onRetry={() => void record.refetch()} />
          ) : current ? (
            <>
              <p>当前版本 {current.version}</p>
              <a
                href={current.link}
                target="_blank"
                rel="noreferrer"
                className="text-primary underline"
              >
                {current.text}
              </a>
            </>
          ) : (
            <p>署名使用所属成果版本。请人工核对原件，提交时由服务端核实当前版本。</p>
          )}
          {active && changed && (
            <p role="alert" className="text-danger">
              目标已变更，请复核原始申请，不能按旧版本办理。
            </p>
          )}
          <div className="mt-4">
            <Button
              disabled={busy || record.isFetching}
              variant="secondary"
              onClick={() => {
                reload()
                void record.refetch()
              }}
            >
              重新核对状态与版本
            </Button>
          </div>
        </Card>
      </div>
      <ReviewForm
        {...access}
        item={item}
        blocked={busy || record.isFetching || !!record.error || !!changed}
        setBusy={setBusy}
        reload={reload}
        checkTarget={async () => {
          const result = await record.refetch()
          if (result.error) throw result.error
          return result.data?.version
        }}
      />
    </>
  )
}
