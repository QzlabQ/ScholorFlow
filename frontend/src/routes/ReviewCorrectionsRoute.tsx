import { useSession } from '@/features/auth'
import { ReviewCorrections } from '@/features/notification'
import { AdminLayout } from '@/layouts/WorkspaceLayout'

export default function ReviewCorrectionsRoute() {
  const { api, verify } = useSession()
  return (
    <AdminLayout title="纠错办理">
      <ReviewCorrections api={api} verify={verify} />
    </AdminLayout>
  )
}
