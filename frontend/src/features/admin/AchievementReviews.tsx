import { useState } from 'react'
import {
  Button,
  Card,
  DataTable,
  ErrorState,
  Input,
  LoadingState,
  Pagination,
} from '@/components/ui'
import { ReviewForm, ReviewStatus } from './ReviewForm'
import {
  describeError,
  statuses,
  types,
  useReviewQueue,
  type QueueFilters,
  type ReviewItem,
  type ReviewSession,
} from './reviews'

type Selection = { items: ReviewItem[]; batch: boolean }
const initial: QueueFilters = { status: '', q: '', page: 1, size: 20 }

export default function AchievementReviews(session: ReviewSession) {
  const [filters, setFilters] = useState(initial)
  const [draft, setDraft] = useState(initial)
  const [selection, setSelection] = useState<Selection>()
  const [selectedRows, setChecked] = useState<ReviewItem[]>([])
  const [notice, setNotice] = useState('')
  const queue = useReviewQueue(session, filters)

  function search(next: QueueFilters) {
    setChecked([])
    setNotice('')
    setDraft(next)
    setFilters(next)
    if (
      next.status === filters.status &&
      next.q === filters.q &&
      next.size === filters.size &&
      next.page === filters.page
    )
      void queue.refetch()
  }

  function open(items: ReviewItem[], batch: boolean) {
    setSelection({ items, batch })
    setNotice('')
  }

  if (selection)
    return (
      <ReviewForm
        session={session}
        {...selection}
        close={(message) => {
          setSelection(undefined)
          setChecked([])
          setNotice(message ?? '')
          void queue.refetch()
        }}
      />
    )

  const page = queue.data
  const pending = page?.items.filter((item) => item.review_status === 'pending') ?? []
  // 列表更新后，已离开本页或版本发生变化的记录需要重新勾选。
  const checked = pending.filter((item) => selectedRows.includes(item))
  const all = checked.length > 0 && checked.length === pending.length
  const pageCount = page ? Math.max(1, Math.ceil(page.total / page.page_size)) : 1
  return (
    <div className="grid gap-5">
      <Card>
        <form
          className="flex flex-wrap items-end gap-4"
          onSubmit={(e) => {
            e.preventDefault()
            search({ ...draft, q: draft.q.trim(), page: 1 })
          }}
        >
          <div className="min-w-48 flex-1">
            <Input
              type="search"
              label="题名或成果编号"
              maxLength={200}
              value={draft.q}
              onChange={(e) => setDraft({ ...draft, q: e.target.value })}
              placeholder="输入题名关键词或完整编号"
            />
          </div>
          <label className="grid gap-1.5 font-semibold">
            审核结论
            <select
              className="h-10 rounded-(--radius-sm) border border-line bg-surface px-3 font-normal"
              value={draft.status}
              onChange={(e) =>
                setDraft({ ...draft, status: e.target.value as QueueFilters['status'] })
              }
            >
              <option value="">全部结论</option>
              {Object.entries(statuses).map(([value, label]) => (
                <option key={value} value={value}>
                  {label}
                </option>
              ))}
            </select>
          </label>
          <label className="grid gap-1.5 font-semibold">
            每页条数
            <select
              className="h-10 rounded-(--radius-sm) border border-line bg-surface px-3 font-normal"
              value={draft.size}
              onChange={(e) => setDraft({ ...draft, size: Number(e.target.value) })}
            >
              {[20, 50, 100].map((n) => (
                <option key={n}>{n}</option>
              ))}
            </select>
          </label>
          <Button type="submit" className="h-10">
            应用筛选
          </Button>
          <Button variant="secondary" className="h-10" onClick={() => search(initial)}>
            重置
          </Button>
        </form>
      </Card>
      {notice && (
        <p
          role="status"
          className="rounded-(--radius-sm) bg-green-50 p-4 wrap-anywhere text-success"
        >
          {notice}
        </p>
      )}
      {queue.isFetching ? (
        <LoadingState label="正在读取审核队列" />
      ) : queue.isError ? (
        <ErrorState message={describeError(queue.error)} onRetry={() => search(filters)} />
      ) : (
        page && (
          <Card>
            <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
              <div>
                <h2 className="text-lg font-bold text-ink">
                  审核队列{' '}
                  <span className="ml-2 text-sm font-normal text-muted">共 {page.total} 项</span>
                </h2>
                <p className="mt-1 text-sm text-muted">
                  审核通过后仍为私有，核对无误后可逐项公开。
                </p>
              </div>
              {session.admin && (
                <div className="flex flex-wrap items-center gap-4">
                  <label className="flex items-center gap-2 text-sm">
                    <input
                      type="checkbox"
                      disabled={!pending.length}
                      checked={all}
                      onChange={(e) => setChecked(e.target.checked ? pending : [])}
                    />
                    全选本页待审成果
                  </label>
                  <Button disabled={!checked.length} onClick={() => open(checked, true)}>
                    批量通过（{checked.length}）
                  </Button>
                </div>
              )}
            </div>
            <DataTable
              label="成果审核队列"
              rows={page.items}
              rowKey={(item) => item.achievement_id}
              emptyMessage="没有符合条件的成果。"
              columns={[
                ...(session.admin
                  ? [
                      {
                        key: 'check',
                        header: '选择',
                        render: (item: ReviewItem) => (
                          <input
                            className="size-4 accent-primary"
                            type="checkbox"
                            aria-label={'选择' + item.title}
                            disabled={item.review_status !== 'pending'}
                            checked={checked.includes(item)}
                            onChange={(e) =>
                              setChecked(
                                e.target.checked
                                  ? [...checked, item]
                                  : checked.filter((row) => row !== item),
                              )
                            }
                          />
                        ),
                      },
                    ]
                  : []),
                {
                  key: 'work',
                  header: '成果',
                  render: (item) => (
                    <div className="min-w-48 max-w-xl wrap-anywhere">
                      <p className="font-semibold text-ink">{item.title}</p>
                      <p className="mt-1 text-xs text-muted">
                        {types[item.type]} · 版本 {item.record_version} · {item.achievement_id}
                      </p>
                    </div>
                  ),
                },
                {
                  key: 'status',
                  header: '审核结论与公开状态',
                  render: (item) => <ReviewStatus item={item} />,
                },
                {
                  key: 'source',
                  header: '核对信息',
                  render: (item) => (
                    <div className="text-sm whitespace-nowrap text-muted">
                      {item.source_ids.length} 个来源
                      {item.quality_flags.length > 0 && (
                        <p className="text-warning">{item.quality_flags.length} 条质量提示</p>
                      )}
                    </div>
                  ),
                },
                {
                  key: 'detail',
                  header: '操作',
                  render: (item) => (
                    <Button
                      className="whitespace-nowrap"
                      variant="secondary"
                      aria-label={'核对' + item.title}
                      onClick={() => open([item], false)}
                    >
                      核对
                    </Button>
                  ),
                },
              ]}
            />
            <div className="mt-5">
              {filters.page > pageCount ? (
                <Button variant="secondary" onClick={() => search({ ...filters, page: pageCount })}>
                  返回末页
                </Button>
              ) : (
                <Pagination
                  page={page.page}
                  pageCount={pageCount}
                  onPageChange={(next) => search({ ...filters, page: next })}
                />
              )}
            </div>
          </Card>
        )
      )}
    </div>
  )
}
