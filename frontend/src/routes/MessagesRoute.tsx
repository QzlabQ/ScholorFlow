import { useSession } from '@/features/auth'
import { Inbox, NotificationRecords } from '@/features/notification'
import { AdminLayout, ResearcherLayout } from '@/layouts/WorkspaceLayout'
export default function MessagesRoute({ admin }: { admin: boolean }) {
  const { api, verify } = useSession()
  return admin ? (
    <AdminLayout title="投递与操作记录">
      <NotificationRecords api={api} verify={verify} />
    </AdminLayout>
  ) : (
    <ResearcherLayout title="个人消息">
      <Inbox api={api} verify={verify} />
    </ResearcherLayout>
  )
}
