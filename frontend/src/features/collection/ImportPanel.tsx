import { useState } from 'react'
import { Button, Card, ConfirmDialog, Input } from '@/components/ui'
import {
  problem,
  uploadFile,
  validateFile,
  type Access,
  type Source,
  type Receipt,
} from './sources'
import { useSubmission } from './useSubmission'

type Props = { access: Access; source: Source; reload: () => void }

export function ImportPanel({ access, source, reload }: Props) {
  const [file, setFile] = useState<File>()
  const [warning, setWarning] = useState('')
  const [receipt, setReceipt] = useState<Receipt>()
  const [confirm, setConfirm] = useState(false)
  const [checking, setChecking] = useState(false)
  const [fileKey, setFileKey] = useState(0)
  const upload = useSubmission(
    access,
    () => uploadFile(access.api, source, file!),
    (result) => {
      setReceipt(result)
      setFile(undefined)
      setFileKey((key) => key + 1)
    },
    true,
  )
  const allowed = source.enabled && !!source.verified_at
  const busy = checking || upload.state === 'saving'

  async function lookup(importId: string) {
    setReceipt(undefined)
    setWarning('')
    if (!/^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(importId)) {
      setWarning('请填写完整的文件编号。')
      return
    }
    setChecking(true)
    try {
      const { data } = await access.api.get('/sources/{source_id}/imports/{import_id}', {
        path: { source_id: source.source_id, import_id: importId },
      })
      if (data.source_id !== source.source_id || data.import_id !== importId.toLowerCase()) {
        setWarning('文件与当前来源不匹配，请重新核对。')
        return
      }
      setReceipt(data)
    } catch (error) {
      setWarning(problem(error, true))
    } finally {
      setChecking(false)
    }
  }

  return (
    <Card title="文件导入">
      <p className="mb-3 text-sm wrap-anywhere text-muted">
        当前来源为 {source.source_name}
        。上传仅保存原件，创建文件采集任务时请使用同一来源和文件编号。
      </p>
      {allowed ? (
        <div className="grid gap-3">
          <Input
            key={fileKey}
            label="选择文件"
            type="file"
            accept=".csv,.jsonl"
            hint="支持 UTF-8 CSV 或 JSON Lines，单份最多 50 MiB。"
            disabled={checking || upload.state !== 'idle'}
            className="py-1.5 file:mr-3 file:text-primary"
            onChange={(e) => {
              const candidate = e.target.files?.[0]
              setFile(candidate)
              setWarning(candidate ? validateFile(candidate) : '')
              setReceipt(undefined)
            }}
          />
          <div>
            {upload.state === 'stale' ? (
              <Button variant="secondary" onClick={reload}>
                重新核对来源
              </Button>
            ) : (
              <Button
                loading={upload.state === 'saving'}
                disabled={busy || !file || !!validateFile(file)}
                onClick={() => {
                  setWarning('')
                  setReceipt(undefined)
                  setConfirm(true)
                }}
              >
                {upload.state === 'retry' ? '重试原上传' : '上传文件'}
              </Button>
            )}
          </div>
          {upload.error && (
            <p className="text-danger" role="alert">
              {upload.error}
            </p>
          )}
        </div>
      ) : (
        <p className="rounded-(--radius-sm) bg-amber-50 p-3 text-warning">
          当前来源已停用或尚未核实许可，不能上传文件。
        </p>
      )}
      <form
        className="mt-5 flex flex-wrap items-end gap-3 border-t border-line pt-4"
        onSubmit={(event) => {
          event.preventDefault()
          if (!busy) void lookup(String(new FormData(event.currentTarget).get('id')).trim())
        }}
      >
        <div className="min-w-52 flex-1">
          <Input
            label="核对已有文件编号"
            name="id"
            required
            disabled={busy}
            placeholder="输入上传回执中的编号"
          />
        </div>
        <Button
          variant="secondary"
          type="submit"
          className="h-10"
          loading={checking}
          disabled={busy}
        >
          核对归属
        </Button>
      </form>
      {warning && (
        <p role="alert" className="mt-3 text-danger">
          {warning}
        </p>
      )}
      {receipt && (
        <div
          role="status"
          className="mt-4 grid gap-1 rounded-(--radius-sm) bg-green-50 p-4 text-sm wrap-anywhere"
        >
          <strong className="text-success">已确认文件属于 {source.source_name}</strong>
          <p>文件编号 {receipt.import_id}</p>
          <p>来源编号 {receipt.source_id}</p>
          <p>文件大小 {receipt.size_bytes} 字节</p>
        </div>
      )}
      <ConfirmDialog
        open={confirm}
        title="核对文件来源"
        description={`将“${file?.name}”上传到“${source.source_name}”（${source.source_id}）。如来源不符，请取消并重新选择。`}
        confirmLabel="确认上传"
        onCancel={() => setConfirm(false)}
        onConfirm={() => {
          setConfirm(false)
          void upload.submit()
        }}
      />
    </Card>
  )
}
