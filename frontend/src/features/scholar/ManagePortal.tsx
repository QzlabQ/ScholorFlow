import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Link } from 'react-router'
import { Button, Card, ErrorState, LoadingState } from '@/components/ui'
import {
  denied,
  problem,
  readSettings,
  useSave,
  type Access,
  type Owner,
  type Settings,
} from './management'
import { ManagedWorks } from './ManagedWorks'

export function ManagePortal({ works, ...access }: Access & { works: boolean }) {
  const [lost, revoke] = useState(false)
  const result = useQuery({
    queryKey: ['portal-settings', access.portal],
    queryFn: ({ signal }) => readSettings(access, signal),
    retry: false,
    gcTime: 0,
  })
  if (lost || denied(result.error))
    return (
      <Card title="门户管理权已失效">
        <p role="alert">已停止编辑。请核对当前登录身份和认领进度。</p>
        <Link className="text-primary underline" to="/researcher/claims">
          查看认领进度
        </Link>
      </Card>
    )
  if (result.error)
    return <ErrorState message={problem(result.error)} onRetry={() => void result.refetch()} />
  if (!result.data) return <LoadingState label="正在核对门户管理权" />
  const owner = { ...access, revoke: () => revoke(true) }
  return (
    <div className="grid gap-5">
      <div className="flex flex-wrap gap-4 items-center text-sm">
        <Link className="text-primary underline" to={'/scholars/' + access.portal}>
          查看公开门户
        </Link>
        <Link className="text-primary underline" to={works ? '/researcher' : '/researcher/works'}>
          {works ? '编辑门户设置' : '管理代表作'}
        </Link>
        <p>更改仅影响本人主页。正式署名、其他作者主页和全站检索不受影响。</p>
      </div>
      {works ? (
        <ManagedWorks owner={owner} />
      ) : (
        <SettingsForm owner={owner} initial={result.data} refresh={() => void result.refetch()} />
      )}
    </div>
  )
}
function SettingsForm({
  owner,
  initial,
  refresh,
}: {
  owner: Owner
  initial: Settings
  refresh: () => void
}) {
  const [base, setBase] = useState(initial)
  const [text, edit] = useState(initial.display_text)
  const [policy, change] = useState(initial.field_policy)
  const [review, show] = useState(false)
  const save = useSave<Settings>(
    owner,
    (value) => {
      setBase(value)
      edit(value.display_text)
      change(value.field_policy)
      show(false)
      refresh()
    },
    async (uncertain) => {
      const latest = await readSettings(owner)
      if (
        uncertain &&
        latest.version === base.version &&
        latest.display_text === base.display_text &&
        latest.field_policy.show_orcid === base.field_policy.show_orcid &&
        latest.field_policy.show_research_area === base.field_policy.show_research_area
      )
        return true
      if (text === base.display_text) edit(latest.display_text)
      change({
        show_orcid:
          policy.show_orcid === base.field_policy.show_orcid
            ? latest.field_policy.show_orcid
            : policy.show_orcid,
        show_research_area:
          policy.show_research_area === base.field_policy.show_research_area
            ? latest.field_policy.show_research_area
            : policy.show_research_area,
      })
      setBase(latest)
      show(true)
      return false
    },
  )
  const changed =
    policy.show_orcid !== base.field_policy.show_orcid ||
    policy.show_research_area !== base.field_policy.show_research_area
  function submit() {
    const request = owner.api.prepare('patch', '/portals/{portal_id}/settings', {
      path: { portal_id: owner.portal },
      body:
        text === base.display_text
          ? { expected_version: base.version, field_policy: policy }
          : {
              expected_version: base.version,
              display_text: text,
              ...(changed && { field_policy: policy }),
            },
    })
    void save.run(async () => {
      const { data } = await request.send()
      if (data.portal_id !== owner.portal) throw new Error()
      return data
    })
  }
  return (
    <Card title="主页展示设置">
      <p className="text-sm text-muted mb-4">
        版本 {base.version} · 仅展示正式资料允许公开的字段。
      </p>
      <fieldset disabled={save.busy || !!save.retry || !!save.recheck} className="grid gap-4">
        <label className="grid gap-2">
          个人介绍
          <textarea
            className="border border-line rounded p-3"
            rows={6}
            maxLength={2000}
            value={text}
            onChange={(e) => {
              edit(e.target.value)
              save.clear()
            }}
          />
        </label>
        {(['show_orcid', 'show_research_area'] as const).map((k) => (
          <label key={k}>
            <input
              type="checkbox"
              checked={policy[k]}
              onChange={(e) => {
                change({ ...policy, [k]: e.target.checked })
                save.clear()
              }}
            />{' '}
            {k === 'show_orcid' ? '展示 ORCID' : '展示研究方向'}
          </label>
        ))}
        {review && (
          <p className="wrap-anywhere">
            当前服务器内容 · {base.display_text || '无介绍'} · ORCID{' '}
            {base.field_policy.show_orcid ? '展示' : '隐藏'} · 研究方向{' '}
            {base.field_policy.show_research_area ? '展示' : '隐藏'}
          </p>
        )}
        <div className="flex items-center flex-wrap gap-4">
          <Button disabled={!changed && text === base.display_text} onClick={submit}>
            保存设置
          </Button>
          <Link
            className="text-primary underline"
            to={owner.correctionLink({
              target_type: 'portal',
              target_id: owner.portal,
              expected_version: base.version,
            })}
          >
            门户资料纠错
          </Link>
        </div>
      </fieldset>
      {save.recheck && (
        <Button disabled={save.busy} onClick={save.recheck}>
          重新核对
        </Button>
      )}
      {save.retry && (
        <Button disabled={save.busy} onClick={save.retry}>
          重试原请求
        </Button>
      )}
      {save.message && <p role="status">{save.message}</p>}
      {save.error && (
        <p className="text-danger mt-3" role="alert">
          {save.error}
        </p>
      )}
    </Card>
  )
}
