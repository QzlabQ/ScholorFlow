import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ApiError } from '@/api/client'
import {
  Button,
  Card,
  DataTable,
  ErrorState,
  LoadingState,
  Pagination,
  StatusBadge,
} from '@/components/ui'
import { Comparison } from './Comparison'
import { DecisionPanel, type Receipt } from './DecisionPanel'
import { UndoPanel } from './UndoPanel'
import {
  checkDetail,
  decisions,
  kinds,
  label,
  problem,
  readOptions,
  score,
  type Access,
  type Candidate,
} from './matching'

type Filter = Candidate['decision'] | ''
type View =
  | { kind: 'list' }
  | { kind: 'review'; row: Candidate }
  | { kind: 'result'; receipt: Receipt }
  | { kind: 'undo'; receipt?: Receipt }

async function readFailed(access: Access, error: unknown): Promise<never> {
  if (error instanceof ApiError && error.status === 403) await access.verify()
  throw error
}

function Review({
  access,
  row,
  complete,
  back,
}: {
  access: Access
  row: Candidate
  complete: (result: Receipt) => void
  back: () => void
}) {
  const [reason, setReason] = useState('')
  const [conflict, setConflict] = useState(false)
  const detail = useQuery({
    ...readOptions,
    queryKey: ['match-detail', access.operator, row.candidate_id],
    queryFn: async ({ signal }) => {
      const { data, requestId } = await access.api
        .get('/match-candidates/{candidate_id}', {
          path: { candidate_id: row.candidate_id },
          signal,
        })
        .catch((error) => readFailed(access, error))
      return checkDetail(row, data, requestId)
    },
  })
  if (detail.isFetching || detail.isPending) return <LoadingState label="正在核对两端原件" />
  if (detail.isError)
    return (
      <Card title="无法核实候选">
        <ErrorState
          message={'未能读取完整证据，已停止处理。' + problem(detail.error)}
          onRetry={() => void detail.refetch()}
        />
        <Button className="mt-4" variant="secondary" onClick={back}>
          返回列表
        </Button>
      </Card>
    )
  const data = detail.data
  return (
    <div className="grid gap-4">
      <p className="text-sm text-muted">候选编号 {row.candidate_id}</p>
      {conflict && (
        <p className="text-danger" role="alert">
          提交发生冲突，已重新读取资料。请核对两端版本和处理状态，再决定是否继续。
        </p>
      )}
      <Comparison detail={data} />
      {data.candidate.decision === 'pending' ? (
        <DecisionPanel
          access={access}
          detail={data}
          reason={reason}
          changeReason={setReason}
          refresh={() => {
            setConflict(true)
            void detail.refetch()
          }}
          complete={complete}
          back={back}
        />
      ) : (
        <div className="flex items-center justify-between gap-3">
          <p>该候选已处理，不能重复提交。</p>
          <Button variant="secondary" onClick={back}>
            返回列表
          </Button>
        </div>
      )}
    </div>
  )
}

export default function MatchReviewPage(access: Access) {
  const [view, setView] = useState<View>({ kind: 'list' })
  const [filter, setFilter] = useState<Filter>('pending')
  const [page, setPage] = useState(1)
  const list = useQuery({
    ...readOptions,
    queryKey: ['match-candidates', access.operator, filter, page],
    enabled: view.kind === 'list',
    queryFn: async ({ signal }) =>
      (
        await access.api
          .get('/match-candidates', {
            query: { ...(filter && { decision: filter }), page, page_size: 20 },
            signal,
          })
          .catch((error) => readFailed(access, error))
      ).data,
  })
  function back() {
    setView({ kind: 'list' })
  }
  function complete(receipt: Receipt) {
    setView({ kind: 'result', receipt })
  }
  if (view.kind === 'review')
    return <Review access={access} row={view.row} complete={complete} back={back} />
  if (view.kind === 'undo' && access.admin) {
    const receipt = view.receipt
    return (
      <UndoPanel
        access={access}
        receipt={receipt}
        back={receipt ? () => complete(receipt) : back}
        complete={complete}
      />
    )
  }
  if (view.kind === 'result') {
    const { receipt } = view
    return (
      <Card title="处理结果">
        <div className="grid gap-4">
          <p role="status" className="wrap-anywhere">
            {receipt.message}
          </p>
          {receipt.version && <p>记录版本 {receipt.version}</p>}
          {receipt.mergeId && (
            <div className="grid gap-1 rounded-(--radius-sm) bg-(--canvas) p-4">
              <p>合并编号 {receipt.mergeId}</p>
              <p className="text-sm text-muted">
                请保存合并编号和版本，管理员可据此核对并撤销。后续修订须另行核实。
              </p>
            </div>
          )}
          <div className="flex gap-3">
            <Button onClick={back}>返回列表</Button>
            {receipt.mergeId && access.admin && (
              <Button variant="danger" onClick={() => setView({ kind: 'undo', receipt })}>
                撤销合并
              </Button>
            )}
          </div>
        </div>
      </Card>
    )
  }
  const pages = list.data ? Math.max(1, Math.ceil(list.data.total / list.data.page_size)) : 1
  if (list.isSuccess && !list.isFetching && page > pages) setPage(pages)

  return (
    <Card>
      <div className="grid gap-5">
        <div className="flex flex-wrap items-center gap-3">
          <h2 className="mr-auto text-lg font-bold text-ink">
            候选列表{list.isSuccess && !list.isFetching && '（' + list.data.total + '）'}
          </h2>
          <label className="flex items-center gap-2 text-sm">
            处理状态
            <select
              value={filter}
              className="min-h-10 rounded-(--radius-sm) border border-line bg-surface px-3"
              onChange={(e) => {
                setFilter(e.target.value as Filter)
                setPage(1)
              }}
            >
              <option value="">全部</option>
              {Object.entries(decisions).map(([value, text]) => (
                <option key={value} value={value}>
                  {text}
                </option>
              ))}
            </select>
          </label>
          <Button
            variant="secondary"
            disabled={list.isFetching}
            onClick={() => void list.refetch()}
          >
            刷新列表
          </Button>
          {access.admin && (
            <Button variant="secondary" onClick={() => setView({ kind: 'undo' })}>
              凭回执撤销合并
            </Button>
          )}
        </div>
        {list.isPending || list.isFetching ? (
          <LoadingState label="正在读取候选" />
        ) : list.isError ? (
          <ErrorState message={problem(list.error)} onRetry={() => void list.refetch()} />
        ) : (
          <>
            <DataTable
              label="匹配候选"
              rows={list.data.items}
              rowKey={(row) => row.candidate_id}
              emptyMessage="没有符合当前状态的候选。"
              columns={[
                {
                  key: 'type',
                  header: '候选类型',
                  render: (row) => (
                    <div>
                      <strong>{kinds[row.entity_type]}</strong>
                      <p className="mt-1 max-w-55 text-xs wrap-anywhere text-muted">
                        {row.candidate_id}
                      </p>
                    </div>
                  ),
                },
                {
                  key: 'score',
                  header: '匹配分',
                  render: (row) => <span className="tabular-nums">{score(row.score)}</span>,
                },
                {
                  key: 'level',
                  header: '证据等级',
                  render: (row) => (
                    <StatusBadge
                      tone={row.evidence_level === 'conflict' ? 'danger' : 'neutral'}
                      label={label(row.evidence_level)}
                    />
                  ),
                },
                { key: 'status', header: '处理状态', render: (row) => decisions[row.decision] },
                {
                  key: 'action',
                  header: '操作',
                  render: (row) => (
                    <Button variant="secondary" onClick={() => setView({ kind: 'review', row })}>
                      查看详情
                    </Button>
                  ),
                },
              ]}
            />
            {pages > 1 && <Pagination page={page} pageCount={pages} onPageChange={setPage} />}
          </>
        )}
      </div>
    </Card>
  )
}
