import { AccountMenu, useSession } from '@/features/auth'
import { canVisit, workspacePages } from '@/routes/workspacePages'
import { Link, useLocation, matchPath } from 'react-router'
import type { ReactNode } from 'react'

type WorkspaceLayoutProps = {
  children: ReactNode
  kind: 'researcher' | 'admin'
  title: string
}

export function WorkspaceLayout({ children, kind, title }: WorkspaceLayoutProps) {
  const { pathname } = useLocation()
  const { account } = useSession()
  const items = workspacePages.filter(
    (page) => page.kind === kind && account && canVisit(page, account),
  )
  const workspaceName = kind === 'admin' ? '管理工作区' : '个人工作区'

  return (
    <div className="min-h-screen bg-(--canvas)">
      <aside
        aria-label={workspaceName}
        className="flex flex-col overflow-y-auto bg-ink px-4 py-3 text-white lg:fixed lg:inset-y-0 lg:left-0 lg:w-60 lg:py-6"
      >
        <Link className="mb-2 px-3 text-xl font-bold lg:mb-8" to="/">
          ScholarFlow
        </Link>
        <nav aria-label={`${workspaceName}导航`} className="flex flex-wrap gap-1 lg:grid">
          {items.map((item) => (
            <Link
              aria-current={matchPath(item.to, pathname) ? 'page' : undefined}
              className={`rounded-(--radius-sm) px-3 py-2 text-sm hover:bg-white/10 hover:text-white ${matchPath(item.to, pathname) ? 'bg-white/15 font-semibold text-white' : 'text-white/85'}`}
              key={item.to}
              to={item.to}
            >
              {item.title}
            </Link>
          ))}
        </nav>
      </aside>
      <div className="min-h-screen lg:ml-60">
        <header className="flex min-h-[var(--header-h)] flex-wrap items-center justify-between gap-2 border-b border-line bg-surface px-4 lg:px-8">
          <h1 className="text-lg font-bold text-ink">{title}</h1>
          <div className="flex items-center gap-6">
            <Link className="text-sm font-semibold text-primary hover:underline" to="/">
              返回前台
            </Link>
            <AccountMenu />
          </div>
        </header>
        <main className="mx-auto max-w-[1376px] p-6 max-[1220px]:p-4">{children}</main>
      </div>
    </div>
  )
}

export function ResearcherLayout({
  children,
  title = '个人工作区',
}: {
  children: ReactNode
  title?: string
}) {
  return (
    <WorkspaceLayout kind="researcher" title={title}>
      {children}
    </WorkspaceLayout>
  )
}

export function AdminLayout({
  children,
  title = '管理工作区',
}: {
  children: ReactNode
  title?: string
}) {
  return (
    <WorkspaceLayout kind="admin" title={title}>
      {children}
    </WorkspaceLayout>
  )
}
