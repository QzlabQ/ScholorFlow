import { AdminLayout } from '@/layouts/WorkspaceLayout'
import { useSession } from '@/features/auth'
import { ClaimReviewPage } from '@/features/claimReview/ClaimReviewPage'

export default function ClaimReviewRoute() {
  const { api, account, verify } = useSession()
  return (
    <AdminLayout title="认领审核">
      <ClaimReviewPage api={api} account={account} verify={verify} />
    </AdminLayout>
  )
}
