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
  const onSearchPage = location.pathname === '/'

  return (
    <>
      <header className="border-b border-[#eaeaea] bg-surface text-[#111]">
        <div className="shell flex h-[57px] items-center gap-10">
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
          <nav aria-label="公开页面" className="flex h-full">
            <Link
              aria-current={onSearchPage ? 'page' : undefined}
              className={`grid place-items-center border-b-3 px-2 ${onSearchPage ? 'border-primary font-bold text-primary' : 'border-transparent text-text hover:text-primary'}`}
              to="/"
            >
              成果检索
            </Link>
          </nav>
          {!authPage && (
            <nav aria-label="账号与工作区" className="ml-auto flex items-center gap-5">
              <HeaderActions />
            </nav>
          )}
        </div>
      </header>
      {children}
    </>
  )
}
