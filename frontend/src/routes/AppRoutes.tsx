import { Link, Route, Routes } from 'react-router'
import { ApiPreview } from './ApiPreview'
import { ExamplePage } from './ExamplePage'
import { workspacePages } from './workspacePages'
import { WorkspacePreview } from './WorkspacePreview'

export function AppRoutes() {
  return (
    <Routes>
      <Route path="/" element={<ExamplePage />} />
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
