import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Link } from 'react-router'
import { Button, Card, Input, LoadingState, ErrorState, Pagination } from '@/components/ui'
import { denied, findItem, problem, useSave, type Owner, type Item } from './management'
import { uuid } from './portal'

export function ManagedWorks({ owner }: { owner: Owner }) {
  const [id, select] = useState('')
  const [page, go] = useState(1)
  const [published, toggle] = useState(false)
  const [error, warn] = useState('')
  const [message, report] = useState('')
  const { api, portal } = owner
  const list = useQuery({
    queryKey: ['managed-items', portal, published, page],
    gcTime: 0,
    retry: false,
    enabled: !id,
    queryFn: async ({ signal }) => {
      const path = { portal_id: portal }
      const query = { page, page_size: 10 }
      if (published) {
        const { data } = await api.get('/portals/{portal_id}/achievements', { path, query, signal })
        if (data.portal_id !== portal) throw new Error('门户不符')
        return {
          ...data,
          items: data.items.map((w) => ({
            id: w.achievement_id,
            name: w.title,
            status: w.year?.toString() ?? '年份未提供',
          })),
        }
      }
      const { data } = await api.get('/portals/{portal_id}/items', { path, query, signal })
      return {
        ...data,
        items: data.items.map((w) => ({
          id: w.achievement_id,
          name: w.display_text || '未填写展示说明',
          status: w.visibility === 'private' ? '本人主页已隐藏' : '允许展示',
        })),
      }
    },
  })
  function choose(value: string) {
    select(value)
    warn('')
    report('')
  }
  if (id)
    return (
      <LoadItem
        owner={owner}
        id={id}
        close={() => choose('')}
        done={(item) => {
          choose('')
          report(
            item.visibility === 'private'
              ? '已从本人主页隐藏该成果。'
              : '已保存展示设置，实际展示仍受正式公开范围限制。',
          )
        }}
      />
    )
  if (denied(list.error)) return <p role="alert">当前无法访问这份列表，请重新核对门户管理权。</p>
  return (
    <Card title="代表作与成果展示">
      <p className="text-muted text-sm">
        选择公开成果，或输入本人已核实的成果编号。添加展示项不会更改正式资料或公开顺序。
      </p>
      <form
        className="my-4 flex flex-wrap gap-3 items-end"
        onSubmit={(e) => {
          e.preventDefault()
          const value = String(new FormData(e.currentTarget).get('id')).trim().toLowerCase()
          if (!uuid.test(value)) {
            warn('请输入完整的成果编号。')
            return
          }
          choose(value)
        }}
      >
        <Input label="成果编号" name="id" required />
        <Button type="submit">核对代表作</Button>
        <Link to="/" target="_blank" rel="noreferrer" className="text-primary underline py-2">
          检索成果
        </Link>
      </form>
      {error && (
        <p role="alert" className="text-danger">
          {error}
        </p>
      )}
      {message && (
        <p role="status" className="text-primary">
          {message}
        </p>
      )}
      <div className="my-4 flex gap-2">
        {['本人展示项', '当前公开成果'].map((name, i) => (
          <Button
            key={name}
            aria-pressed={published === !!i}
            variant={published === !!i ? 'primary' : 'secondary'}
            onClick={() => {
              toggle(!!i)
              go(1)
              report('')
            }}
          >
            {name}
          </Button>
        ))}
      </div>
      {list.error ? (
        <ErrorState message={problem(list.error)} onRetry={() => void list.refetch()} />
      ) : !list.data ? (
        <LoadingState label="正在读取成果" />
      ) : (
        <>
          {!list.data.items.length && <p>当前页暂无记录。</p>}
          <ul className="divide-y divide-line">
            {list.data.items.map((row) => (
              <li key={row.id} className="flex flex-wrap justify-between gap-3 items-center py-4">
                <div className="min-w-0 wrap-anywhere">
                  <strong>{row.name}</strong>
                  <p className="text-sm text-muted">
                    {row.status} · {row.id}
                  </p>
                </div>
                <Button variant="secondary" onClick={() => choose(row.id)}>
                  编辑展示
                </Button>
              </li>
            ))}
          </ul>
          <Pagination
            page={page}
            pageCount={Math.max(page, Math.ceil(list.data.total / list.data.page_size))}
            onPageChange={go}
          />
        </>
      )}
    </Card>
  )
}

type EditorProps = { owner: Owner; id: string; close: () => void; done: (item: Item) => void }
function LoadItem(props: EditorProps) {
  const { owner, id } = props
  const result = useQuery({
    queryKey: ['edit-item', owner.portal, id],
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: async ({ signal }) => {
      const item = await findItem(owner, id, signal)
      const {
        data: { work },
      } = await owner.api.get('/achievements/{achievement_id}', {
        path: { achievement_id: id },
        signal,
      })
      if (work.achievement_id !== id) throw new Error('成果不匹配')
      return { item, work }
    },
  })
  if (result.error)
    return (
      <>
        <Button onClick={props.close}>返回列表</Button>
        <ErrorState
          message={'无法读取该成果，请核对编号、公开状态和管理权。' + problem(result.error)}
          onRetry={() => void result.refetch()}
        />
      </>
    )
  if (!result.data) return <LoadingState label="正在核对成果和展示版本" />
  const { work, item } = result.data
  return (
    <Card title={work.title}>
      <div className="flex gap-4 flex-wrap text-primary underline mb-5">
        <Link to={'/achievements/' + id} target="_blank" rel="noreferrer">
          查看正式成果
        </Link>
        <Link
          to={owner.correctionLink({
            target_type: 'achievement',
            target_id: id,
            expected_version: work.record_version,
          })}
        >
          正式资料纠错
        </Link>
      </div>
      <ItemEditor {...props} initial={item} />
    </Card>
  )
}
function ItemEditor({ owner, id, initial, close, done }: EditorProps & { initial: Item | null }) {
  const [base, update] = useState(initial)
  const [text, edit] = useState(initial?.display_text ?? '')
  const [hidden, hide] = useState(initial?.visibility === 'private')
  const [review, show] = useState(false)
  const save = useSave<Item>(owner, done, async (uncertain) => {
    const latest = await findItem(owner, id)
    if (!latest) throw new Error('暂未查到该展示项')
    if (
      uncertain &&
      base &&
      latest.version === base.version &&
      latest.display_text === base.display_text &&
      latest.visibility === base.visibility
    )
      return true
    if (text === (base?.display_text ?? '')) edit(latest.display_text)
    if (base && hidden === (base.visibility === 'private')) hide(latest.visibility === 'private')
    update(latest)
    show(true)
    return false
  })
  function submit() {
    const request = owner.api.prepare('put', '/portals/{portal_id}/items/{achievement_id}', {
      path: { portal_id: owner.portal, achievement_id: id },
      body: {
        expected_version: base?.version ?? 0,
        display_text: text,
        visibility: hidden ? 'private' : 'public',
      },
    })
    void save.run(async () => {
      const {
        data: { item },
      } = await request.send()
      if (item.achievement_id !== id) throw new Error('展示项不符')
      return item
    })
  }
  return (
    <div className="grid gap-4">
      <p className="text-sm text-muted wrap-anywhere">
        {id} · {base ? '展示版本 ' + base.version : '首次添加展示项'}
      </p>
      <fieldset className="grid gap-4" disabled={save.busy || !!save.retry || !!save.recheck}>
        <label className="grid gap-2">
          代表作展示说明
          <textarea
            className="border border-line rounded p-3"
            maxLength={500}
            rows={4}
            value={text}
            onChange={(e) => {
              edit(e.target.value)
              save.clear()
            }}
          />
        </label>
        <label>
          <input
            type="checkbox"
            checked={hidden}
            onChange={(e) => {
              hide(e.target.checked)
              save.clear()
            }}
          />{' '}
          仅从本人主页隐藏
        </label>
        {review && base && (
          <p className="wrap-anywhere">
            最新展示项 · {base.visibility === 'private' ? '隐藏' : '允许展示'} ·{' '}
            {base.display_text || '无说明'}
          </p>
        )}
        <div>
          <Button onClick={submit}>{hidden ? '保存并隐藏' : '保存展示项'}</Button>
        </div>
      </fieldset>
      {save.error && (
        <p role="alert" className="text-danger">
          {save.error}
        </p>
      )}
      <div className="flex gap-3">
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
        <Button disabled={save.busy} variant="secondary" onClick={close}>
          返回列表
        </Button>
      </div>
    </div>
  )
}
