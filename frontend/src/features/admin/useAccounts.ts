import { useQuery } from '@tanstack/react-query'
import { useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import { prepareAction, type Api, type Action } from './accounts'

export type AccountPageProps = {
  api: Api
  operatorId: string
  verify: () => Promise<boolean>
  recheck: () => void
}

type Filters = { q: string; enabled: boolean | undefined; page: number }
type Submission = ReturnType<typeof prepareAction>

export function problem(error: unknown) {
  return error instanceof ApiError
    ? error.message + ' 请求编号 ' + error.requestId
    : '暂时无法完成操作，请稍后重试。'
}

const readOptions = {
  retry: false,
  gcTime: 0,
  refetchOnWindowFocus: false,
  refetchOnReconnect: false,
}

export function useAccounts({ api, operatorId, verify, recheck }: AccountPageProps) {
  const [filters, setFilters] = useState<Filters>({ q: '', enabled: undefined, page: 1 })
  const [panel, setPanel] = useState<string | null>(null)
  const [mode, setMode] = useState<'view' | 'roles' | 'reset'>('view')
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const [confirmation, setConfirmation] = useState<Submission>()
  const [retry, setRetry] = useState<Submission>()
  const [saving, setSaving] = useState(false)
  const running = useRef(false)
  const selected = panel && panel !== 'create' ? panel : undefined

  async function readFailed(cause: unknown): Promise<never> {
    // 仅在身份真的变化时重建工作区，避免同一管理员收到 403 后反复挂载查询。
    if (cause instanceof ApiError && cause.status === 403) await verify()
    throw cause
  }

  const list = useQuery({
    ...readOptions,
    queryKey: ['admin-accounts', operatorId, filters],
    queryFn: async ({ signal }) => {
      const { q, enabled, page } = filters
      const query = {
        page,
        page_size: 20,
        ...(q && { q }),
        ...(enabled !== undefined && { enabled }),
      }
      return (await api.get('/admin/accounts', { query, signal }).catch(readFailed)).data
    },
  })
  const detail = useQuery({
    ...readOptions,
    queryKey: ['admin-account', operatorId, selected],
    enabled: !!selected,
    queryFn: async ({ signal }) => {
      if (!selected) throw new Error('尚未选择账号')
      const result = await api
        .get('/admin/accounts/{account_id}', {
          path: { account_id: selected },
          signal,
        })
        .catch(readFailed)
      if (result.data.account.account_id !== selected)
        throw new ApiError(200, 'INVALID_RESPONSE', result.requestId)
      return result.data.account
    },
  })

  // 并发停用或调整筛选范围后，当前页可能已不存在。
  if (list.isSuccess) {
    const lastPage = Math.max(1, Math.ceil(list.data.total / list.data.page_size))
    if (filters.page > lastPage) setFilters({ ...filters, page: lastPage })
  }

  function open(next: string | null) {
    setPanel(next)
    setMode('view')
    setNotice('')
    setError('')
    setRetry(undefined)
  }

  function search(next: Filters) {
    open(null)
    if (next.q === filters.q && next.enabled === filters.enabled && next.page === filters.page) {
      void list.refetch()
    } else setFilters(next)
  }

  function ask(action: Action) {
    setNotice('')
    setError('')
    setConfirmation(prepareAction(api, action, operatorId))
  }

  async function submit(request: Submission) {
    if (running.current) return
    running.current = true
    setSaving(true)
    setConfirmation(undefined)
    setError('')
    const self = selected === operatorId
    try {
      if (!(await verify())) {
        setError('登录状态已变化，请核对当前身份后重试。')
        return
      }
      setRetry(undefined)
      const id = await request.send()
      open(id)
      if (self) {
        recheck()
        return
      }
      setNotice(request.success)
      if (id === selected) await detail.refetch()
      await list.refetch()
    } catch (cause) {
      setError(problem(cause))
      if (!(cause instanceof ApiError)) return
      if (cause.status === 409) {
        const trace = ' 请求编号 ' + cause.requestId
        if (!selected) {
          setError('创建发生冲突，请核对登录名是否已使用。' + trace)
          return
        }
        // 旧版本绝不自动重发。保留编辑中的字段，先刷新目标的权限与版本。
        const latest = await detail.refetch()
        if (latest.isSuccess) {
          const changed = latest.data.version !== detail.data?.version
          const protectedAdmin = latest.data.enabled && latest.data.roles.includes('admin')
          const message = changed
            ? '账号已被修改。已读取最新版本，请核对后重新确认。'
            : protectedAdmin
              ? '变更未生效。请核对当前权限，系统须保留至少一名启用的管理员。'
              : '变更未生效，请核对账号状态和版本后重新确认。'
          setError(message + trace)
        }
        void list.refetch()
      } else if (cause.status === 403) {
        recheck()
      } else if (cause.status === 0 || cause.status >= 500) {
        // 只在本页内保留这次操作，手动重试沿用原始请求键和内容。
        setRetry(request)
      }
    } finally {
      running.current = false
      setSaving(false)
    }
  }

  return {
    filters,
    search,
    panel,
    open,
    mode,
    setMode,
    list,
    detail,
    notice,
    error,
    saving,
    // 原生模态框已阻止背景交互。禁用触发按钮会导致关闭时无法归还焦点。
    busy: saving || !!retry,
    confirmation,
    cancel: () => setConfirmation(undefined),
    ask,
    submit,
    retry,
    edit: () => {
      setRetry(undefined)
      setError('')
    },
  }
}
