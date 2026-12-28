import { useState } from 'react'
import { ApiError } from '@/api/client'
import { Button, Card, Input } from '@/components/ui'
import type { Receipt } from './DecisionPanel'
import type { Access } from './matching'
import { Reason } from './Reason'
import { useSubmission } from './useSubmission'

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i

export function UndoPanel({
  access,
  receipt,
  back,
  complete,
}: {
  access: Access
  receipt: Receipt | undefined
  back: () => void
  complete: (result: Receipt) => void
}) {
  const [number, setNumber] = useState(receipt?.mergeId ?? '')
  const [version, setVersion] = useState(receipt?.version?.toString() ?? '')
  const [reason, setReason] = useState('')
  const { ask, feedback, locked, saving } = useSubmission(access)
  const id = number.trim().toLowerCase()
  const valid =
    uuid.test(id) &&
    /^[1-9]\d*$/.test(version) &&
    Number.isSafeInteger(Number(version)) &&
    !!reason.trim()

  function submit() {
    if (!access.admin || !valid || locked) return
    const request = access.api.prepare('post', '/merges/{merge_id}/reversals', {
      path: { merge_id: id },
      body: { expected_version: Number(version), reason: reason.trim() },
    })
    ask({
      title: '撤销合并',
      description:
        '将按合并编号 ' +
        id +
        ' 核对保留对象第 ' +
        version +
        ' 版。撤销将恢复合并前的两份资料及关联，生成新版本。已有后续修订时将停止操作。',
      confirmLabel: '确认撤销',
      send: async () => {
        const { data, requestId } = await request.send()
        if (data.merge_id !== id) throw new ApiError(200, 'INVALID_RESPONSE', requestId)
        complete({
          message: '合并已撤销，已恢复对象 ' + data.restored_id + ' 及原有关联。',
          version: data.record_version,
        })
      },
    })
  }

  return (
    <Card title="撤销合并">
      <div className="grid gap-4">
        <p className="text-sm text-muted">
          仅限管理员。请使用合并回执中的编号和保留对象版本，不能使用候选编号。
        </p>
        <fieldset className="grid gap-4" disabled={locked}>
          <div className="grid grid-cols-[2fr_1fr] gap-4">
            <Input
              label="合并编号"
              value={number}
              readOnly={!!receipt}
              onChange={(e) => setNumber(e.target.value)}
              error={number && !uuid.test(id) ? '请输入回执中的完整 UUID' : ''}
            />
            <Input
              label="保留对象版本"
              value={version}
              readOnly={!!receipt}
              inputMode="numeric"
              onChange={(e) => setVersion(e.target.value)}
              error={version && !/^[1-9]\d*$/.test(version) ? '请输入正整数' : ''}
            />
          </div>
          <Reason label="撤销理由" value={reason} onChange={setReason} />
        </fieldset>
        {feedback}
        <div className="flex justify-end gap-3">
          <Button variant="secondary" disabled={saving} onClick={back}>
            取消
          </Button>
          <Button variant="danger" disabled={!valid || locked} onClick={submit}>
            提交撤销
          </Button>
        </div>
      </div>
    </Card>
  )
}
