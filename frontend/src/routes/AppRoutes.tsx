import { lazy, Suspense } from 'react'
import { createPath, Link, Navigate, Outlet, Route, Routes, useLocation } from 'react-router'
import { createAppClient } from '@/app/api'
import { ErrorState, LoadingState } from '@/components/ui'
import { AccountSettingsPage, AuthPage, SessionProvider, useSession } from '@/features/auth'
import { PublicLayout } from '@/layouts/PublicLayout'
import { AdminLayout } from '@/layouts/WorkspaceLayout'
import { ApiPreview } from './ApiPreview'
import { PublicDetailPage } from './PublicDetailPage'
import { PublicSearchPage } from './PublicSearchPage'
import { canVisit, workspacePages, type WorkspacePage } from './workspacePages'
import { WorkspacePreview } from './WorkspacePreview'

const ReviewRoute = lazy(() => import('./ReviewCorrectionsRoute'))
const CorrectionsRoute = lazy(() => import('./CorrectionsRoute'))
const AchievementReviews = lazy(() => import('@/features/admin/AchievementReviews'))
const ClaimReviewRoute = lazy(() => import('./ClaimReviewRoute'))
const MessagesRoute = lazy(() => import('./MessagesRoute'))
const ClaimsRoute = lazy(() => import('./ClaimsRoute'))
const AccountsPage = lazy(() =>
  import('@/features/admin').then(({ AccountsPage }) => ({ default: AccountsPage })),
)
const StatisticsPage = lazy(() => import('@/features/statistics/StatisticsPage'))
const ScholarPortalPage = lazy(() =>
  import('@/features/scholar/ScholarPortalPage').then((module) => ({
    default: module.ScholarPortalPage,
  })),
)

const TasksPage = lazy(() => import('@/features/collection/TasksPage'))
const SourcesPage = lazy(() => import('@/features/collection/SourcesPage'))
const MatchReviewPage = lazy(() => import('@/features/admin/matching'))

const ManagePortalRoute = lazy(() => import('./ManagePortalRoute'))

function Portal() {
  const session = useSession()
  return (
    <Suspense fallback={<LoadingState label="正在加载学者门户" />}>
      <ScholarPortalPage session={session} />
    </Suspense>
  )
}

function Workspace({ page }: { page?: WorkspacePage }) {
  const location = useLocation()
  const { loading, error, retry, account, api, verify } = useSession()
  if (loading) return <LoadingState label="正在确认登录状态" />
  if (error)
    return (
      <PublicLayout authPage>
        <main className="mx-auto max-w-md py-16">
          <ErrorState message={error} onRetry={retry} />
        </main>
      </PublicLayout>
    )
  if (!account) return <Navigate replace to="/login" state={{ from: createPath(location) }} />
  if ((page?.to === '/researcher' || page?.to === '/researcher/works') && canVisit(page, account)) {
    return (
      <Suspense fallback={<LoadingState label="正在加载本人门户" />}>
        <ManagePortalRoute works={page.to === '/researcher/works'} />
      </Suspense>
    )
  }
  if (!page) {
    const staff = account.roles.some((role) => role !== 'researcher')
    return <Navigate replace to={staff ? '/admin' : '/researcher'} />
  }
  if (page.to === '/admin/tasks' && canVisit(page, account)) {
    return (
      <AdminLayout title={page.title}>
        <Suspense fallback={<LoadingState label="正在加载任务" />}>
          <TasksPage api={api} verify={verify} admin={account.roles.includes('admin')} />
        </Suspense>
      </AdminLayout>
    )
  }
  const allowed = canVisit(page, account)
  if (allowed && (page.to === '/admin/notifications' || page.to === '/researcher/messages'))
    return (
      <Suspense fallback={<LoadingState label="正在加载消息" />}>
        <MessagesRoute admin={page.kind === 'admin'} />
      </Suspense>
    )
  if (allowed && page.to === '/admin/sources') {
    return (
      <AdminLayout title={page.title}>
        <Suspense fallback={<LoadingState label="正在加载来源与导入" />}>
          <SourcesPage api={api} verify={verify} admin={account.roles.includes('admin')} />
        </Suspense>
      </AdminLayout>
    )
  }
  if (allowed && page.to === '/admin/corrections')
    return (
      <Suspense fallback={<LoadingState label="正在加载纠错办理" />}>
        <ReviewRoute />
      </Suspense>
    )
  if (!allowed) {
    return (
      <PublicLayout>
        <main className="shell py-16">
          <h1 className="mb-4 text-xl font-bold">当前账号无权访问此页面</h1>
          <Link to="/workspace" className="text-primary hover:underline">
            进入我的工作区
          </Link>
        </main>
      </PublicLayout>
    )
  }
  if (page.to === '/researcher/account') return <AccountSettingsPage />
  if (page.to === '/admin/review') {
    return (
      <AdminLayout title={page.title}>
        <Suspense fallback={<LoadingState label="正在加载成果审核" />}>
          <AchievementReviews
            api={api}
            verify={verify}
            admin={account.roles.includes('admin')}
            accountId={account.account_id}
          />
        </Suspense>
      </AdminLayout>
    )
  }
  if (page.to === '/admin/matches')
    return (
      <AdminLayout title={page.title}>
        <Suspense fallback={<LoadingState label="正在加载候选记录" />}>
          <MatchReviewPage
            key={account.account_id}
            api={api}
            operator={account.account_id}
            admin={account.roles.includes('admin')}
            verify={verify}
          />
        </Suspense>
      </AdminLayout>
    )
  if (page.to === '/admin/claims')
    return (
      <Suspense fallback={<LoadingState label="正在加载认领审核" />}>
        <ClaimReviewRoute />
      </Suspense>
    )
  if (page.to === '/admin/accounts')
    return (
      <AdminLayout title={page.title}>
        <Suspense fallback={<LoadingState label="正在加载账号管理" />}>
          <AccountsPage api={api} operatorId={account.account_id} verify={verify} recheck={retry} />
        </Suspense>
      </AdminLayout>
    )
  return <WorkspacePreview key={page.to} page={page} />
}

export function AppRoutes() {
  return (
    <Routes>
      <Route
        element={
          <SessionProvider createClient={createAppClient}>
            <Outlet />
          </SessionProvider>
        }
      >
        <Route path="/" element={<PublicSearchPage />} />
        <Route
          path="/statistics"
          element={
            <Suspense fallback={<LoadingState label="正在加载成果统计" />}>
              <StatisticsPage />
            </Suspense>
          }
        />
        <Route path="/achievements/:id" element={<PublicDetailPage kind="achievement" />} />
        <Route path="/scholar-records/:id" element={<PublicDetailPage kind="scholar" />} />
        <Route path="/institutions/:id" element={<PublicDetailPage kind="institution" />} />
        <Route path="/scholars/:portalId" element={<Portal />} />
        <Route
          path="/corrections"
          element={
            <Suspense fallback={<LoadingState label="正在加载纠错与申诉" />}>
              <CorrectionsRoute />
            </Suspense>
          }
        />
        <Route
          element={
            <PublicLayout authPage>
              <Outlet />
            </PublicLayout>
          }
        >
          <Route path="/login" element={<AuthPage mode="login" />} />
          <Route path="/register" element={<AuthPage mode="register" />} />
        </Route>
        <Route path="/workspace" element={<Workspace />} />
        <Route
          path="/researcher/claims"
          element={
            <Suspense fallback={<LoadingState label="正在加载认领申请" />}>
              <ClaimsRoute />
            </Suspense>
          }
        />
        {workspacePages
          .filter((page) => page.to !== '/researcher/claims')
          .map((page) => (
            <Route key={page.to} path={page.to} element={<Workspace page={page} />} />
          ))}
      </Route>
      {import.meta.env.DEV && import.meta.env.VITE_API_MOCK && (
        <Route path="/dev/api" element={<ApiPreview />} />
      )}
      <Route
        path="*"
        element={
          <main className="shell py-16">
            <h1 className="text-2xl font-bold">找不到这个页面</h1>
            <Link className="text-primary underline" to="/">
              返回成果检索
            </Link>
          </main>
        }
      />
    </Routes>
  )
}
