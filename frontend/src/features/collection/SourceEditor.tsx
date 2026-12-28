import { useState } from 'react'
import { Button, Card, ConfirmDialog, Input } from '@/components/ui'
import { saveSource, validateSource, type Access, type Draft, type Source } from './sources'
import { useSubmission } from './useSubmission'

function localTime(value?: string) {
  if (!value) return ''
  const d = new Date(value)
  return new Date(d.getTime() - d.getTimezoneOffset() * 60000).toISOString().slice(0, 19)
}

type Props = { access: Access; source?: Source; back: () => void; saved: (source: Source) => void }

export function SourceEditor({ access, source, back, saved }: Props) {
  const [enabled, setEnabled] = useState(source?.enabled ?? false)
  const [verified, setVerified] = useState(localTime(source?.verified_at))
  const [draft, setDraft] = useState<Draft>()
  const [error, setError] = useState('')
  const [confirm, setConfirm] = useState(false)
  const save = useSubmission(access, () => saveSource(access.api, draft!, source), saved)
  const label = !source ? '登记来源' : source.enabled && !enabled ? '停用来源' : '替换配置'

  return (
    <Card title={source ? '修改来源配置' : '登记来源'}>
      {source && (
        <p className="mb-5 text-sm wrap-anywhere text-muted">
          {source.source_name} · 版本 {source.config_version} · {source.source_id}
        </p>
      )}
      <form
        className="grid max-w-3xl gap-4"
        onSubmit={(event) => {
          event.preventDefault()
          if (save.state === 'retry') {
            setConfirm(true)
            return
          }
          const values = new FormData(event.currentTarget)
          const field = (name: string) => String(values.get(name) ?? '').trim()
          const next: Draft = {
            source_name: field('name'),
            endpoint: field('endpoint'),
            license_note: field('license'),
            enabled,
            min_interval_ms: Number(field('interval')),
            ...(verified && {
              verified_at:
                verified === localTime(source?.verified_at) && source?.verified_at
                  ? source.verified_at
                  : new Date(verified).toISOString(),
            }),
          }
          const issue = validateSource(next)
          setError(issue)
          if (!issue) {
            setDraft(next)
            setConfirm(true)
          }
        }}
      >
        <fieldset className="grid gap-4" disabled={save.state !== 'idle'}>
          <Input
            label="来源名称"
            name="name"
            maxLength={200}
            defaultValue={source?.source_name}
            required
          />
          <Input
            label="读取入口"
            name="endpoint"
            maxLength={2048}
            defaultValue={source?.endpoint}
            required
            hint="自动采集使用不含凭据的 HTTPS 地址。使用文件时可填“文件导入，学校公开成果目录”。"
          />
          <label className="grid gap-2 font-semibold">
            许可说明
            <textarea
              className="rounded-(--radius-sm) border border-line p-3 font-normal"
              rows={3}
              name="license"
              defaultValue={source?.license_note}
              maxLength={2000}
              required
              placeholder="请说明许可依据、允许使用的资料和限制条件"
            />
          </label>
          <div className="grid gap-4 sm:grid-cols-2">
            <Input
              label="最短访问间隔（毫秒）"
              type="number"
              name="interval"
              min={1000}
              max={2147483647}
              defaultValue={source?.min_interval_ms ?? 1000}
              required
            />
            <Input
              label="许可核验时间（本地时间）"
              type="datetime-local"
              step={1}
              value={verified}
              onChange={(e) => setVerified(e.target.value)}
            />
          </div>
          <label className="flex items-center gap-2 font-semibold">
            <input
              type="checkbox"
              checked={enabled}
              onChange={(e) => setEnabled(e.target.checked)}
            />
            启用来源
          </label>
          <p className="text-sm text-muted">核实许可后才能启用。仅供人工核验的来源请保持停用。</p>
        </fieldset>
        {(error || save.error) && (
          <p className="text-danger" role="alert">
            {error || save.error}
          </p>
        )}
        <div className="flex gap-3">
          {save.state !== 'stale' && (
            <Button type="submit" loading={save.state === 'saving'}>
              {save.state === 'retry' ? '重试原请求' : label}
            </Button>
          )}
          <Button variant="secondary" disabled={save.state === 'saving'} onClick={back}>
            {save.state === 'stale' ? '重新读取' : '取消'}
          </Button>
        </div>
      </form>
      <ConfirmDialog
        open={confirm}
        title={label}
        confirmLabel={'确认' + label}
        description={`「${draft?.source_name}」${enabled ? '将启用，请确认许可覆盖当前入口。' : '将保持停用，不允许新的采集和文件上传。'}`}
        onCancel={() => setConfirm(false)}
        onConfirm={() => {
          setConfirm(false)
          void save.submit()
        }}
      />
    </Card>
  )
}
