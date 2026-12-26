import { useState } from 'react'
import { ApiError } from '@/api/client'
import { createAppClient } from '@/app/api'
import { Button, Input } from '@/components/ui'

// 只在指定模拟场景的开发服务器中挂载，从用户已打开的第 1 版表单开始。
export function ApiPreview() {
  const [expired, setExpired] = useState(false)
  const [api] = useState(() => createAppClient({ onSessionExpired: () => setExpired(true) }))
  const [draft, setDraft] = useState('模拟研究员甲')
  const [version, setVersion] = useState(1)
  const [current, setCurrent] = useState('')
  const [busy, setBusy] = useState(false)
  const [hint, setHint] = useState('')

  async function save() {
    setBusy(true)
    try {
      const edit = api.prepare('patch', '/accounts/me', {
        body: { display_name: draft.trim(), expected_version: version },
      })
      const { data } = await edit.send()
      setVersion(data.account.version)
      setCurrent('')
      setHint('已保存第 ' + data.account.version + ' 版。')
    } catch (error) {
      setHint(error instanceof ApiError ? error.message : '请求失败。')
      if (error instanceof ApiError && error.status === 409) {
        const latest = await api.get('/accounts/me').catch(() => undefined)
        if (latest) {
          setCurrent(latest.data.account.display_name)
          setVersion(latest.data.account.version)
        } else {
          setHint('暂时无法读取最新资料，请稍后重试。')
        }
      }
    } finally {
      setBusy(false)
    }
  }

  return (
    <main className="mx-auto grid max-w-lg gap-5 px-6 py-16">
      <h1 className="text-2xl font-bold text-ink">模拟修改个人资料</h1>
      <p className="text-muted">仅使用本地模拟数据，刷新后恢复初始资料。</p>
      <Input
        label="显示名称"
        value={draft}
        disabled={busy}
        onChange={(event) => setDraft(event.target.value)}
      />
      <div role="status">
        <p>{hint}</p>
        {current && (
          <p>
            第 {version} 版中的名称为“{current}”。请核对上方输入后再保存。
          </p>
        )}
      </div>
      <Button loading={busy} disabled={!draft.trim() || expired} onClick={save}>
        {current ? '已核对，保存我的修改' : '保存修改'}
      </Button>
    </main>
  )
}
