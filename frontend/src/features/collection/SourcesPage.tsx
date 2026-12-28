import { useState } from 'react'
import {
  Button,
  Card,
  DataTable,
  ErrorState,
  LoadingState,
  Pagination,
  StatusBadge,
} from '@/components/ui'
import { ImportPanel } from './ImportPanel'
import { SourceEditor } from './SourceEditor'
import { problem, useSources, useSource, type Access, type Source } from './sources'

function Badge({ source }: { source: Source }) {
  return (
    <StatusBadge
      label={source.enabled ? '已启用' : '已停用'}
      tone={source.enabled ? 'success' : 'neutral'}
    />
  )
}

function SourceDetails({
  access,
  id,
  back,
  saved,
}: {
  access: Access
  id: string
  back: () => void
  saved: (source: Source) => void
}) {
  const [editing, setEditing] = useState(false)
  const query = useSource(access.api, id)
  const current = query.data
  function reload() {
    setEditing(false)
    void query.refetch()
  }
  if (editing && current)
    return (
      <SourceEditor
        access={access}
        source={current}
        back={reload}
        saved={(updated) => {
          saved(updated)
          reload()
        }}
      />
    )
  return (
    <div className="grid gap-4">
      <div className="flex items-center justify-between gap-3">
        <Button variant="secondary" onClick={back}>
          返回来源列表
        </Button>
        {current && !query.isFetching && !query.isError && access.admin && (
          <Button onClick={() => setEditing(true)}>修改配置与启停</Button>
        )}
      </div>
      {query.isFetching ? (
        <LoadingState label="正在核对来源" />
      ) : query.isError ? (
        <ErrorState message={problem(query.error)} onRetry={reload} />
      ) : (
        current && (
          <div className="grid items-start gap-5 xl:grid-cols-2">
            <Card title="当前来源">
              <div className="mb-5 flex flex-wrap items-center gap-3">
                <h3 className="text-xl font-semibold wrap-anywhere text-ink">
                  {current.source_name}
                </h3>
                <Badge source={current} />
              </div>
              <dl className="grid grid-cols-[6rem_minmax(0,1fr)] gap-3 text-sm wrap-anywhere">
                <dt className="text-muted">来源编号</dt>
                <dd>{current.source_id}</dd>
                <dt className="text-muted">配置版本</dt>
                <dd>{current.config_version}</dd>
                <dt className="text-muted">读取入口</dt>
                <dd>{current.endpoint}</dd>
                <dt className="text-muted">访问间隔</dt>
                <dd>至少 {current.min_interval_ms} 毫秒</dd>
                <dt className="text-muted">许可核验</dt>
                <dd>
                  {current.verified_at
                    ? new Date(current.verified_at).toLocaleString('zh-CN')
                    : '尚未核验'}
                </dd>
                <dt className="text-muted">许可说明</dt>
                <dd className="whitespace-pre-wrap">{current.license_note}</dd>
              </dl>
            </Card>
            <ImportPanel
              access={access}
              source={current}
              key={current.config_version}
              reload={reload}
            />
          </div>
        )
      )}
    </div>
  )
}

export default function SourcesPage(access: Access) {
  const [status, setStatus] = useState('')
  const [page, setPage] = useState(1)
  const [selection, setSelection] = useState('')
  const [notice, setNotice] = useState('')
  function saved(s: Source) {
    setNotice(
      `已保存“${s.source_name}”，配置版本为 ${s.config_version}，当前${s.enabled ? '已启用' : '已停用'}。`,
    )
    setSelection(s.source_id)
  }
  function choose(value: string) {
    setNotice('')
    setSelection(value)
  }
  return (
    <div className="grid gap-5">
      {notice && (
        <p
          className="rounded-(--radius-sm) bg-green-50 p-4 wrap-anywhere text-success"
          role="status"
        >
          {notice}
        </p>
      )}
      {selection === 'new' && access.admin ? (
        <SourceEditor access={access} back={() => choose('')} saved={saved} />
      ) : selection ? (
        <SourceDetails access={access} id={selection} back={() => choose('')} saved={saved} />
      ) : (
        <SourceList
          access={access}
          status={status}
          page={page}
          choose={choose}
          filter={(value) => {
            setStatus(value)
            setPage(1)
          }}
          go={setPage}
        />
      )}
    </div>
  )
}

function SourceList({
  access,
  status,
  page,
  choose,
  filter,
  go,
}: {
  access: Access
  status: string
  page: number
  choose: (id: string) => void
  filter: (value: string) => void
  go: (page: number) => void
}) {
  const query = useSources(access.api, status, page)
  const data = query.data
  const last = data ? Math.max(1, Math.ceil(data.total / data.page_size)) : 1
  return (
    <Card>
      <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-lg font-bold text-ink">数据来源</h2>
          <p className="mt-1 text-sm text-muted">选择来源后可查看许可、上传文件或核对已有文件。</p>
        </div>
        <div className="flex flex-wrap items-center gap-3">
          <select
            aria-label="启用状态"
            className="h-9 rounded-(--radius-sm) border border-line px-3"
            value={status}
            onChange={(e) => filter(e.target.value)}
          >
            <option value="">全部来源</option>
            <option value="enabled">已启用</option>
            <option value="disabled">已停用</option>
          </select>
          <Button variant="secondary" onClick={() => void query.refetch()}>
            刷新
          </Button>
          {access.admin && <Button onClick={() => choose('new')}>登记来源</Button>}
        </div>
      </div>
      {query.isFetching ? (
        <LoadingState label="正在读取来源列表" />
      ) : query.isError ? (
        <ErrorState message={problem(query.error)} onRetry={() => void query.refetch()} />
      ) : (
        data && (
          <>
            <DataTable
              label="来源列表"
              rows={data.items}
              rowKey={(row) => row.source_id}
              emptyMessage="当前条件下没有来源。"
              columns={[
                {
                  key: 'name',
                  header: '来源与编号',
                  render: (s) => (
                    <div className="min-w-48 wrap-anywhere">
                      <p className="font-semibold text-ink">{s.source_name}</p>
                      <span className="text-xs text-muted">{s.source_id}</span>
                    </div>
                  ),
                },
                {
                  key: 'version',
                  header: '配置版本',
                  render: (s) => <span className="text-sm wrap-anywhere">{s.config_version}</span>,
                },
                { key: 'enabled', header: '状态', render: (s) => <Badge source={s} /> },
                {
                  key: 'verified',
                  header: '许可核验',
                  render: (s) =>
                    s.verified_at
                      ? new Date(s.verified_at).toLocaleDateString('zh-CN')
                      : '尚未核验',
                },
                {
                  key: 'details',
                  header: '操作',
                  render: (s) => (
                    <Button
                      className="whitespace-nowrap"
                      variant="secondary"
                      aria-label={'查看' + s.source_name}
                      onClick={() => choose(s.source_id)}
                    >
                      查看来源
                    </Button>
                  ),
                },
              ]}
            />
            <div className="mt-5">
              {page > last ? (
                <Button onClick={() => go(last)}>返回末页</Button>
              ) : (
                <Pagination page={page} pageCount={last} onPageChange={go} />
              )}
            </div>
          </>
        )
      )}
    </Card>
  )
}
