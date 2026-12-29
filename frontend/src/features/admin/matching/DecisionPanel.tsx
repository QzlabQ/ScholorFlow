import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ApiError } from '@/api/client'
import { Button, Card, ErrorState, LoadingState } from '@/components/ui'
import { Reason } from './Reason'
import { useSubmission } from './useSubmission'
import {
  acceptanceBlock,
  adoptionSource,
  outdated,
  problem,
  readOptions,
  type Access,
  type Decision,
  type Detail,
} from './matching'

export type Receipt = { message: string; mergeId?: string; version?: number }
type Props = {
  access: Access
  detail: Detail
  refresh: () => void
  complete: (result: Receipt) => void
  reason: string
  changeReason: (reason: string) => void
  back: () => void
}

export function DecisionPanel({
  access,
  detail,
  refresh,
  complete,
  reason,
  changeReason,
  back,
}: Props) {
  const { candidate, left_original: left, right_original: right } = detail
  const [master, setMaster] = useState('')
  const [adopt, setAdopt] = useState<string[]>([])
  const { ask, locked, saving, feedback } = useSubmission(access, () => {
    setMaster('')
    setAdopt([])
    refresh()
  })
  const signature = candidate.entity_type === 'contribution_scholar'
  const stale = outdated(detail)
  const block = acceptanceBlock(detail)
  const keepLeft = master === left.object_id
  const keep = keepLeft ? left : right
  const other = keepLeft ? right : left
  const fields = [
    ...(left.label !== right.label ? [{ key: 'title', name: '题名', value: other.label }] : []),
    ...(left.year !== right.year && other.year
      ? [{ key: 'year', name: '年份', value: other.year }]
      : []),
  ]
  // 原件编号和来源编号不同。跨原件采用字段前，按原件核实两端登记来源。
  const sources = useQuery({
    ...readOptions,
    queryKey: [
      'match-sources',
      access.operator,
      candidate.candidate_id,
      master,
      detail.left_version,
      detail.right_version,
    ],
    enabled: adopt.length > 0,
    queryFn: async ({ signal }) => {
      try {
        return await adoptionSource(access.api, detail, keepLeft, signal)
      } catch (error) {
        if (error instanceof ApiError && error.status === 403) await access.verify()
        throw error
      }
    },
  })
  const changed = sources.error instanceof ApiError && sources.error.status === 409
  const canDecide = !locked && !stale && !changed && !!reason.trim()
  const canAccept =
    canDecide &&
    !block &&
    (signature || !!master) &&
    (!adopt.length || (sources.isSuccess && !sources.isFetching && !!sources.data))

  function decide(accept: boolean) {
    if (!canDecide || (accept && !canAccept)) return
    const merge = accept && !signature
    const body: Decision = {
      decision: accept ? 'accepted' : 'rejected',
      left_version: detail.left_version,
      right_version: detail.right_version,
      algorithm_version: candidate.algorithm_version,
      reason: reason.trim(),
    }
    if (merge) {
      body.master_id = master
      const source = sources.data
      if (adopt.length && source)
        body.choices = adopt.map((property) => ({ property, source_id: source }))
    }
    const request = access.api.prepare('post', '/match-candidates/{candidate_id}/decisions', {
      path: { candidate_id: candidate.candidate_id },
      body,
    })
    const chosen = fields
      .filter((field) => adopt.includes(field.key))
      .map((field) => field.name)
      .join('、')
    const adoption = chosen ? chosen + '采用另一侧来源。' : '字段沿用保留对象的值。'
    ask({
      title: !accept ? '驳回候选' : signature ? '确认署名归属' : '合并对象',
      confirmLabel: !accept ? '确认驳回' : signature ? '确认署名' : '确认合并',
      description: !accept
        ? `驳回「${left.label}」与「${right.label}」的匹配建议，保留原有记录和关联。`
        : signature
          ? `将左侧署名「${left.label}」关联到右侧学者「${right.label}」（${right.object_id}），不会合并学者档案。`
          : `保留${keepLeft ? '左侧' : '右侧'}「${keep.label}」（${master}），合并另一侧「${other.label}」及其关联。${adoption}撤销需管理员核实。`,
      send: async () => {
        const { data, requestId } = await request.send()
        if (
          data.candidate.candidate_id !== candidate.candidate_id ||
          data.candidate.decision !== body.decision ||
          (merge && (!data.merge_id || !data.record_version))
        )
          throw new ApiError(200, 'INVALID_RESPONSE', requestId)
        complete({
          message: !accept
            ? '候选已驳回，原记录保持独立。'
            : signature
              ? '署名已确认，学者档案保持独立。'
              : '已合并，保留对象为「' + keep.label + '」。',
          ...(merge && data.merge_id && { mergeId: data.merge_id }),
          ...(data.record_version && { version: data.record_version }),
        })
      },
    })
  }

  return (
    <Card title="人工核实">
      <div className="grid gap-4">
        {(stale || changed) && (
          <p role="alert" className="text-danger">
            原件版本与当前版本不一致，请重新比对后处理。当前已禁止提交。
          </p>
        )}
        {block && (
          <p role="alert" className="text-danger">
            {block}
          </p>
        )}
        {!signature && !block && !stale && !changed && (
          <fieldset disabled={locked} className="grid gap-2">
            <legend className="mb-2 font-semibold">选择保留对象</legend>
            <div className="grid grid-cols-2 gap-3">
              {[left, right].map((item, index) => (
                <label
                  key={item.object_id}
                  className="flex cursor-pointer items-start gap-2 rounded-(--radius-sm) border border-line p-3 has-checked:border-primary has-checked:bg-(--primary-soft)"
                >
                  <input
                    className="mt-1.5 accent-primary"
                    type="radio"
                    name="master"
                    checked={master === item.object_id}
                    onChange={() => {
                      setMaster(item.object_id)
                      setAdopt([])
                    }}
                  />
                  <span className="min-w-0 wrap-anywhere">
                    <strong>{index ? '保留右侧' : '保留左侧'}</strong> · {item.label}
                    <span className="block text-sm text-muted">
                      {item.source_name || item.object_id}
                    </span>
                  </span>
                </label>
              ))}
            </div>
            <p className="text-sm text-muted">默认沿用保留对象的字段，合并另一侧的关联和来源。</p>
            {master &&
              candidate.entity_type === 'achievement' &&
              left.record_id &&
              right.record_id &&
              fields.map((field) => (
                <label key={field.key} className="flex items-start gap-2 text-sm wrap-anywhere">
                  <input
                    type="checkbox"
                    className="mt-1 accent-primary"
                    checked={adopt.includes(field.key)}
                    onChange={(e) =>
                      setAdopt(
                        e.target.checked
                          ? [...adopt, field.key]
                          : adopt.filter((key) => key !== field.key),
                      )
                    }
                  />
                  {field.name}改用{keepLeft ? '右侧' : '左侧'}的「{field.value}」
                </label>
              ))}
            {adopt.length > 0 &&
              (sources.isPending ? (
                <LoadingState label="正在核实原件来源" />
              ) : sources.isError ? (
                <ErrorState
                  message={problem(sources.error)}
                  onRetry={() => void sources.refetch()}
                />
              ) : (
                !sources.data && (
                  <p role="alert" className="text-danger">
                    两端已关联同一来源，无法按来源区分。请取消字段选择。
                  </p>
                )
              ))}
          </fieldset>
        )}
        <fieldset disabled={locked}>
          <Reason label="核实理由" value={reason} onChange={changeReason} />
        </fieldset>
        {feedback}
        <div className="flex flex-wrap items-center gap-3">
          <Button disabled={saving} variant="secondary" onClick={back}>
            返回列表
          </Button>
          <Button
            className="ml-auto"
            aria-haspopup="dialog"
            variant="danger"
            disabled={!canDecide}
            onClick={() => decide(false)}
          >
            驳回候选
          </Button>
          <Button aria-haspopup="dialog" disabled={!canAccept} onClick={() => decide(true)}>
            {signature ? '确认署名' : '合并对象'}
          </Button>
        </div>
      </div>
    </Card>
  )
}
