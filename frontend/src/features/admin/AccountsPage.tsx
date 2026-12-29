import {
  Button,
  Card,
  ConfirmDialog,
  DataTable,
  ErrorState,
  Input,
  LoadingState,
  Pagination,
  StatusBadge,
} from '@/components/ui'
import { CreateAccountForm } from './AccountForms'
import { AccountDetails } from './AccountDetails'
import { roleNames, type Profile } from './accounts'
import { problem, useAccounts, type AccountPageProps } from './useAccounts'

export function AccountsPage(props: AccountPageProps) {
  const state = useAccounts(props)
  const { list, detail, panel, busy, open, search, confirmation, retry } = state
  const data = list.data
  const creating = panel === 'create'
  return (
    <div className="grid gap-5">
      <fieldset disabled={busy} className="min-w-0">
        <form
          className="flex flex-wrap items-end gap-3"
          onSubmit={(event) => {
            event.preventDefault()
            const values = new FormData(event.currentTarget)
            const status = values.get('enabled')
            search({
              q: String(values.get('q')).trim().replace(/\s+/g, ' '),
              enabled: status ? status === 'true' : undefined,
              page: 1,
            })
          }}
        >
          <Input
            label="登录名或显示名"
            name="q"
            type="search"
            placeholder="输入登录名或显示名"
            maxLength={200}
            className="w-64"
          />
          <label className="grid gap-1.5 font-semibold text-ink">
            账号状态
            <select
              name="enabled"
              className="min-h-10 w-32 rounded-(--radius-sm) border border-line bg-surface px-3 font-normal"
            >
              <option value="">全部</option>
              <option value="true">已启用</option>
              <option value="false">已停用</option>
            </select>
          </label>
          <Button type="submit" className="min-h-10">
            查询
          </Button>
          <Button
            type="reset"
            className="min-h-10"
            variant="secondary"
            onClick={() => search({ q: '', enabled: undefined, page: 1 })}
          >
            清空筛选
          </Button>
          <Button className="ml-auto min-h-10" disabled={creating} onClick={() => open('create')}>
            新建账号
          </Button>
        </form>
      </fieldset>
      <div
        className={panel ? 'grid grid-cols-[minmax(0,1fr)_min(44%,400px)] items-start gap-4' : ''}
      >
        <Card
          title={data && !list.isError ? '账号列表（' + data.total + '）' : '账号列表'}
          className="min-w-0"
        >
          {list.isPending ? (
            <LoadingState label="正在读取账号列表" />
          ) : list.isError ? (
            <ErrorState message={problem(list.error)} onRetry={() => void list.refetch()} />
          ) : (
            <fieldset className="grid min-w-0 gap-5 text-sm" disabled={busy}>
              <DataTable<Profile>
                label="账号列表"
                rows={list.data.items}
                rowKey={(row) => row.account_id}
                emptyMessage="没有符合条件的账号，请调整筛选条件。"
                columns={[
                  {
                    key: 'login',
                    header: '账号',
                    render: (row) => (
                      <div className="grid justify-items-start gap-1">
                        <button
                          type="button"
                          className="text-left font-semibold text-primary hover:underline aria-pressed:underline wrap-anywhere"
                          aria-pressed={panel === row.account_id}
                          onClick={() => open(row.account_id)}
                        >
                          {row.login_name}
                        </button>
                        <span className="text-muted wrap-anywhere">{row.display_name}</span>
                      </div>
                    ),
                  },
                  ...(panel
                    ? []
                    : [
                        {
                          key: 'institution',
                          header: '单位',
                          render: (row: Profile) => (
                            <span className="wrap-anywhere">
                              {row.institution_name || '未填写'}
                            </span>
                          ),
                        },
                      ]),
                  { key: 'roles', header: '角色', render: (row) => roleNames(row.roles) },
                  {
                    key: 'status',
                    header: '状态',
                    render: (row) => (
                      <StatusBadge
                        className="whitespace-nowrap"
                        label={row.enabled ? '已启用' : '已停用'}
                        tone={row.enabled ? 'success' : 'danger'}
                      />
                    ),
                  },
                ]}
              />
              {list.data.total > list.data.page_size && (
                <Pagination
                  page={list.data.page}
                  pageCount={Math.ceil(list.data.total / list.data.page_size)}
                  onPageChange={(page) => search({ ...state.filters, page })}
                />
              )}
            </fieldset>
          )}
        </Card>
        {panel && (
          <Card
            key={panel}
            aria-label={creating ? '创建账号' : '账号详情'}
            className="sticky top-4 max-h-[calc(100dvh-2rem)] min-w-0 overflow-y-auto"
          >
            <div className="mb-4 flex items-center justify-between">
              <h2 className="text-lg font-bold text-ink">{creating ? '新建账号' : '账号详情'}</h2>
              <Button variant="text" disabled={busy} onClick={() => open(null)}>
                关闭
              </Button>
            </div>
            {state.notice && (
              <p role="status" className="mb-4 text-sm text-success">
                {state.notice}
              </p>
            )}
            {state.saving && (
              <p role="status" className="mb-4 text-sm text-muted">
                正在提交，请稍候…
              </p>
            )}
            {state.error && (
              <p role="alert" className="mb-4 text-sm text-danger wrap-anywhere">
                {state.error}
              </p>
            )}
            {retry && (
              <div className="mb-4 flex flex-wrap gap-2">
                <Button disabled={state.saving} onClick={() => void state.submit(retry)}>
                  重试本次提交
                </Button>
                <Button disabled={state.saving} variant="secondary" onClick={state.edit}>
                  返回编辑
                </Button>
              </div>
            )}
            {creating ? (
              <CreateAccountForm
                busy={busy}
                onSubmit={(input) => state.ask({ kind: 'create', input })}
                onCancel={() => open(null)}
              />
            ) : (
              <>
                {detail.isFetching && <LoadingState label="正在核对账号资料" />}
                {detail.isError && (
                  <ErrorState
                    message={problem(detail.error)}
                    onRetry={() => void detail.refetch()}
                  />
                )}
                {detail.data && (
                  <div hidden={detail.isError}>
                    <AccountDetails
                      profile={detail.data}
                      self={detail.data.account_id === props.operatorId}
                      busy={busy || detail.isFetching || detail.isError}
                      mode={state.mode}
                      changeMode={(mode) => {
                        state.edit()
                        state.setMode(mode)
                      }}
                      ask={state.ask}
                    />
                  </div>
                )}
              </>
            )}
          </Card>
        )}
      </div>
      {confirmation && (
        <ConfirmDialog
          open
          title={confirmation.title}
          description={confirmation.description}
          confirmLabel={confirmation.confirmLabel}
          onConfirm={() => void state.submit(confirmation)}
          onCancel={state.cancel}
        />
      )}
    </div>
  )
}
