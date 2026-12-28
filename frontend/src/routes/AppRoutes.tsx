import { lazy, Suspense } from 'react'
import { Link, Route, Routes } from 'react-router'
import { LoadingState } from '@/components/ui'
import { ApiPreview } from './ApiPreview'
import { PublicDetailPage } from './PublicDetailPage'
import { PublicSearchPage } from './PublicSearchPage'
import { workspacePages } from './workspacePages'
import { WorkspacePreview } from './WorkspacePreview'

const CorrectionsRoute = lazy(() => import('./CorrectionsRoute'))
const StatisticsPage = lazy(() => import('@/features/statistics/StatisticsPage'))
const ScholarPortalPage = lazy(() =>
  import('@/features/scholar/ScholarPortalPage').then((module) => ({
    default: module.ScholarPortalPage,
  })),
)

export function AppRoutes() {
  return (
    <Routes>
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
      <Route
        path="/scholars/:portalId"
        element={
          <Suspense fallback={<LoadingState label="正在加载学者门户" />}>
            <ScholarPortalPage />
          </Suspense>
        }
      />
      <Route
        path="/corrections"
        element={
          <Suspense fallback={<LoadingState label="正在加载纠错与申诉" />}>
            <CorrectionsRoute />
          </Suspense>
        }
      />
      {import.meta.env.DEV && import.meta.env.VITE_API_MOCK && (
        <Route path="/dev/api" element={<ApiPreview />} />
      )}
      {workspacePages.map((page) => (
        <Route
          key={page.to}
          path={page.to}
          element={<WorkspacePreview key={page.to} page={page} />}
        />
      ))}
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
