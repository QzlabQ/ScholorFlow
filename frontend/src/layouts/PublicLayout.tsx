import { createPath, Link, useLocation } from 'react-router'
import type { ReactNode } from 'react'
import { AccountMenu, useSession } from '@/features/auth'

function HeaderActions() {
  const { account, expired, loading, error, retry } = useSession()
  const from = createPath(useLocation())
  if (loading)
    return (
      <span role="status" className="text-muted">
        正在确认登录状态
      </span>
    )
  if (error)
    return (
      <div role="alert" className="flex items-center gap-3 text-muted">
        <span>暂时无法确认登录状态</span>
        <button className="text-primary hover:underline" onClick={retry}>
          重试
        </button>
      </div>
    )
  return (
    <>
      {account ? (
        <AccountMenu />
      ) : (
        <>
          {expired && (
            <span role="status" className="text-warning">
              登录已过期
            </span>
          )}
          <Link className="hover:text-primary" to="/login" state={{ from }}>
            登录
          </Link>
          <Link className="hover:text-primary" to="/register" state={{ from }}>
            注册
          </Link>
        </>
      )}
      <Link
        to="/workspace"
        className="rounded-md bg-[#111] px-4 py-2 font-medium text-white hover:bg-[#27272a]"
      >
        工作区
      </Link>
    </>
  )
}

export function PublicLayout({
  children,
  authPage = false,
}: {
  children: ReactNode
  authPage?: boolean
}) {
  const location = useLocation()
  const links = { '/': '成果检索', '/statistics': '成果统计', '/corrections': '纠错与申诉' }

  return (
    <>
      <header className="border-b border-[#eaeaea] bg-surface text-[#111]">
        <div className="shell flex flex-wrap items-center gap-x-3 gap-y-2 pt-3 lg:h-[57px] lg:gap-10 lg:pt-0">
          <Link
            aria-label="ScholarFlow 首页"
            className="flex items-center gap-2 text-[17px] font-bold tracking-tight"
            to="/"
          >
            <svg aria-hidden="true" width="28" height="28" viewBox="0 0 36 36" fill="none">
              <path d="M2 9 18 2 34 9 18 16Z" fill="currentColor" />
              <path
                d="M2 15 18 22 34 15M2 22 18 29 34 22"
                stroke="currentColor"
                strokeWidth="4"
                strokeLinejoin="round"
              />
            </svg>
            <span aria-hidden="true">ScholarFlow</span>
          </Link>
          <nav
            aria-label="公开页面"
            className="flex h-11 justify-between gap-2 max-lg:order-last max-lg:w-full lg:h-full lg:gap-5"
          >
            {Object.entries(links).map(([to, label]) => (
              <Link
                key={to}
                aria-current={location.pathname === to ? 'page' : undefined}
                className="grid place-items-center border-b-3 border-transparent px-2 text-text hover:text-primary aria-[current=page]:border-primary aria-[current=page]:font-bold aria-[current=page]:text-primary"
                to={to}
              >
                {label}
              </Link>
            ))}
          </nav>
          {!authPage && (
            <nav
              aria-label="账号与工作区"
              className="ml-auto flex flex-wrap items-center gap-3 lg:gap-5"
            >
              <HeaderActions />
            </nav>
          )}
        </div>
      </header>
      {children}
    </>
  )
}
