import { Link } from 'react-router'
import { useSession } from '@/features/auth'
import { correctionLink } from '@/features/notification'
import { ManagePortal } from '@/features/scholar/ManagePortal'
import { ResearcherLayout } from '@/layouts/WorkspaceLayout'
import { Button, Card, Input } from '@/components/ui'

export default function ManagePortalRoute({ works }: { works: boolean }) {
  const { account, api, verify } = useSession()
  const portal = account?.managed_portal_id
  return (
    <ResearcherLayout title={works ? '成果展示' : '个人门户'}>
      {portal ? (
        <ManagePortal
          key={portal}
          portal={portal}
          api={api}
          verify={verify}
          works={works}
          correctionLink={correctionLink}
        />
      ) : (
        <Card title="尚未获得门户管理权">
          <p>检索本人学者资料，从公开门户申请认领。审核通过后即可维护本人主页。</p>
          <form action="/" className="flex flex-wrap gap-3 items-end mt-4">
            <input type="hidden" name="entity_type" value="scholar" />
            <Input label="学者姓名" name="q" required maxLength={200} />
            <Button type="submit">查找学者</Button>
            <Link to="/researcher/claims" className="text-primary underline py-2">
              查看认领进度
            </Link>
          </form>
        </Card>
      )}
    </ResearcherLayout>
  )
}
