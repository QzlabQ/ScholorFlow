import { useEffect, useState, type FormEvent } from 'react'
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router'
import type { components } from '@/api/generated/schema'
import { ApiError } from '@/api/client'
import { createAppClient } from '@/app/api'
import { Button, Input } from '@/components/ui'
import { ErrorState, LoadingState } from '@/components/ui/Feedback'
import { PublicLayout } from '@/layouts/PublicLayout'
import './ExamplePage.css'

type SearchPage = components['schemas']['SearchPage']
type Work = components['schemas']['Work']
type Scholar = components['schemas']['Scholar']
type Institution = components['schemas']['Institution']
type Bucket = components['schemas']['Bucket']
type Entity = 'achievement' | 'scholar' | 'institution'
type WorkType = Work['type']

const entities: { value: Entity; label: string }[] = [
  { value: 'achievement', label: '成果' },
  { value: 'scholar', label: '学者' },
  { value: 'institution', label: '机构' },
]

const workTypes: { value: WorkType; label: string }[] = [
  { value: 'paper', label: '论文' },
  { value: 'project', label: '项目' },
  { value: 'patent', label: '专利' },
  { value: 'award', label: '奖励' },
]

function readEntity(value: string | null): Entity {
  return value === 'scholar' || value === 'institution' ? value : 'achievement'
}

function readPositive(value: string | null, fallback: number) {
  if (!value || !/^[1-9]\d*$/.test(value)) return fallback
  const number = Number(value)
  return Number.isSafeInteger(number) ? number : fallback
}

function orderedAuthors(work: Work) {
  return [...work.authors].sort(
    (left, right) =>
      (left.position_no ?? Number.MAX_SAFE_INTEGER) -
      (right.position_no ?? Number.MAX_SAFE_INTEGER),
  )
}

function resultIdentity(item: Work | Scholar | Institution) {
  if (item.entity_type === 'achievement') {
    return { href: `/achievements/${item.achievement_id}`, title: item.title }
  }
  if (item.entity_type === 'scholar') {
    return { href: `/scholar-records/${item.scholar_id}`, title: item.name }
  }
  return { href: `/institutions/${item.institution_id}`, title: item.name }
}

function itemSummary(item: Work | Scholar | Institution) {
  if (item.entity_type === 'achievement') {
    const authors =
      orderedAuthors(item)
        .map((author) => author.raw_name)
        .join('、') || '作者信息未提供'
    const identifier = item.identifiers[0] ?? '主要标识未提供'
    return `${item.year ?? '年份未提供'} · ${authors} · ${identifier}`
  }
  if (item.entity_type === 'scholar') {
    return item.institutions.map((institution) => institution.name).join('、') || '机构信息未提供'
  }
  return item.aliases.length ? `别名：${item.aliases.join('、')}` : '公开机构资料'
}

function entityTypeLabel(item: Work | Scholar | Institution) {
  if (item.entity_type === 'scholar') return '学者'
  if (item.entity_type === 'institution') return '机构'
  return workTypes.find((type) => type.value === item.type)?.label ?? '成果'
}

function apiMessage(error: unknown, fallback: string) {
  return error instanceof ApiError ? `${error.message}（请求编号 ${error.requestId}）` : fallback
}

export function PublicSearchPage() {
  const [params, setParams] = useSearchParams()
  const location = useLocation()
  const navigate = useNavigate()
  const [api] = useState(() => createAppClient())
  const entity = readEntity(params.get('entity_type'))
  const query = params.get('q') ?? ''
  const page = readPositive(params.get('page'), 1)
  const pageSize = readPositive(params.get('page_size'), 20)
  const selectedTypes = params.getAll('type')
  const selectedInstitutions = params.getAll('institution_id')
  const selectedDomains = params.getAll('domain_id')
  const yearFrom = params.get('year_from') ?? ''
  const yearTo = params.get('year_to') ?? ''
  const sort = params.get('sort') === 'year_desc' ? 'year_desc' : 'relevance'
  const [searchState, setSearchState] = useState<{
    key: string
    result?: SearchPage
    error?: string
  }>()
  const [retryNumber, setRetryNumber] = useState(0)

  const serialized = params.toString()
  useEffect(() => {
    const state =
      location.state && typeof location.state === 'object'
        ? (location.state as Record<string, unknown>)
        : {}
    if (typeof state.restoreScrollY === 'number' && Number.isFinite(state.restoreScrollY)) {
      window.scrollTo(0, Math.max(0, state.restoreScrollY))
    }
  }, [location.key, location.state])
  const from = yearFrom ? Number(yearFrom) : undefined
  const to = yearTo ? Number(yearTo) : undefined
  const validYear =
    (!yearFrom || (Number.isInteger(from) && from! >= 1800 && from! <= 9999)) &&
    (!yearTo || (Number.isInteger(to) && to! >= 1800 && to! <= 9999)) &&
    (from === undefined || to === undefined || from <= to)
  const filterError =
    !validYear || pageSize > 100
      ? '请检查年份范围和每页数量，年份须在 1800 至 9999 且起始年不晚于结束年。'
      : ''
  const requestKeyParams = new URLSearchParams(serialized)
  if (readPositive(requestKeyParams.get('page'), 1) === 1) requestKeyParams.delete('snapshot_token')
  const requestKey = `${requestKeyParams.toString()}/${retryNumber}`
  const currentSearch = searchState?.key === requestKey ? searchState : undefined
  const result = currentSearch?.result
  const error = currentSearch?.error ?? ''
  const loading = !filterError && !currentSearch

  useEffect(() => {
    const current = new URLSearchParams(serialized)
    const effectEntity = readEntity(current.get('entity_type'))
    const effectQuery = current.get('q') ?? ''
    const effectPage = readPositive(current.get('page'), 1)
    const effectPageSize = readPositive(current.get('page_size'), 20)
    const effectYearFrom = current.get('year_from') ?? ''
    const effectYearTo = current.get('year_to') ?? ''
    const effectSort = (current.get('sort') === 'year_desc' ? 'year_desc' : 'relevance') as
      'year_desc' | 'relevance'
    const effectToken = current.get('snapshot_token') ?? undefined
    const effectTypes = current.getAll('type')
    const effectInstitutions = current.getAll('institution_id')
    const effectDomains = current.getAll('domain_id')
    const effectAuthors = current.getAll('author_id')
    const from = effectYearFrom ? Number(effectYearFrom) : undefined
    const to = effectYearTo ? Number(effectYearTo) : undefined
    const validEffectYear =
      (!effectYearFrom || (Number.isInteger(from) && from! >= 1800 && from! <= 9999)) &&
      (!effectYearTo || (Number.isInteger(to) && to! >= 1800 && to! <= 9999)) &&
      (from === undefined || to === undefined || from <= to)
    if (!validEffectYear || effectPageSize > 100) return

    if (searchState?.key === requestKey) return
    const controller = new AbortController()
    const searchQuery = {
      q: effectQuery.trim().replace(/\s+/g, ' '),
      entity_type: effectEntity,
      page: effectPage,
      page_size: effectPageSize,
      sort: effectSort,
      ...(from === undefined ? {} : { year_from: from }),
      ...(to === undefined ? {} : { year_to: to }),
      ...(effectEntity !== 'achievement' || !effectTypes.length
        ? {}
        : { type: effectTypes as WorkType[] }),
      ...(effectEntity !== 'achievement' || !effectInstitutions.length
        ? {}
        : { institution_id: effectInstitutions }),
      ...(effectEntity !== 'achievement' || !effectDomains.length
        ? {}
        : { domain_id: effectDomains }),
      ...(effectEntity !== 'achievement' || !effectAuthors.length
        ? {}
        : { author_id: effectAuthors }),
      ...(effectPage > 1 && effectToken ? { snapshot_token: effectToken } : {}),
    }

    void api
      .get('/search', { query: searchQuery, signal: controller.signal })
      .then(({ data }) => {
        setSearchState({ key: requestKey, result: data })
        if (data.snapshot_token && current.get('snapshot_token') !== data.snapshot_token) {
          const next = new URLSearchParams(serialized)
          next.set('snapshot_token', data.snapshot_token)
          // 更新快照时保留登录返回地址中的页内位置。
          void navigate({ search: next.toString(), hash: location.hash }, { replace: true })
        }
      })
      .catch((requestError: unknown) => {
        if (requestError instanceof DOMException && requestError.name === 'AbortError') return
        if (requestError instanceof ApiError && requestError.status === 409) {
          setSearchState({
            key: requestKey,
            error: '检索凭据已过期或公开范围已变化。当前条件已保留，请重新检索。',
          })
          return
        }
        setSearchState({
          key: requestKey,
          error: apiMessage(requestError, '检索暂时不可用，请稍后重试。'),
        })
      })
    return () => controller.abort()
  }, [api, serialized, retryNumber, requestKey, searchState?.key, navigate, location.hash])

  function update(mutator: (next: URLSearchParams) => void) {
    const next = new URLSearchParams(params)
    mutator(next)
    next.set('page', '1')
    next.delete('snapshot_token')
    setParams(next)
  }

  function setMulti(key: 'type' | 'institution_id' | 'domain_id', value: string) {
    update((next) => {
      const selected = next.getAll(key)
      next.delete(key)
      const values = selected.includes(value)
        ? selected.filter((item) => item !== value)
        : [...selected, value]
      values.forEach((item) => next.append(key, item))
    })
  }

  function applyYearFacet(value: string) {
    const clearing = yearFrom === value && yearTo === value
    update((next) => {
      if (clearing) {
        next.delete('year_from')
        next.delete('year_to')
      } else {
        next.set('year_from', value)
        next.set('year_to', value)
      }
    })
  }

  function setPage(nextPage: number) {
    const next = new URLSearchParams(params)
    next.set('page', String(nextPage))
    if (result?.snapshot_token) next.set('snapshot_token', result.snapshot_token)
    setParams(next)
  }

  function retrySearch() {
    if (error.includes('过期') || error.includes('重新检索')) {
      const next = new URLSearchParams(params)
      next.set('page', '1')
      next.delete('snapshot_token')
      setParams(next)
      return
    }
    setRetryNumber((value) => value + 1)
  }

  const facets = result?.facets
  const pageCount = result ? Math.max(page, Math.ceil(result.total / result.page_size)) : page

  return (
    <PublicLayout>
      <main>
        <section className="search-banner">
          <div className="shell relative">
            <h1 className="mb-5 text-[32px] font-bold tracking-wide text-ink">学术成果检索</h1>
            <div className="mb-3 flex gap-2" role="tablist" aria-label="检索对象">
              {entities.map((item) => (
                <button
                  key={item.value}
                  aria-selected={entity === item.value}
                  className={`rounded-t px-4 py-2 font-medium ${entity === item.value ? 'bg-white text-primary' : 'bg-white/55 text-muted hover:bg-white'}`}
                  onClick={() => {
                    update((next) => {
                      next.set('entity_type', item.value)
                      next.delete('type')
                      next.delete('institution_id')
                      next.delete('domain_id')
                      next.delete('author_id')
                    })
                  }}
                  role="tab"
                  type="button"
                >
                  {item.label}
                </button>
              ))}
            </div>
            <SearchForm
              key={`${entity}:${query}`}
              entity={entity}
              query={query}
              onSubmit={(value) =>
                update((next) => {
                  if (value) next.set('q', value)
                  else next.delete('q')
                })
              }
            />
          </div>
        </section>
        <div className="shell mt-6 grid grid-cols-1 items-start gap-6 pb-12 lg:grid-cols-[300px_minmax(0,1fr)]">
          <aside className="sample-panel grid gap-5 p-4 max-lg:order-last" aria-label="检索筛选">
            <section>
              <h2 className="mb-2 px-2 text-sm font-bold">年份</h2>
              <YearRange
                key={`${yearFrom}:${yearTo}`}
                from={yearFrom}
                to={yearTo}
                onApply={(nextFrom, nextTo) =>
                  update((next) => {
                    if (nextFrom) next.set('year_from', nextFrom)
                    else next.delete('year_from')
                    if (nextTo) next.set('year_to', nextTo)
                    else next.delete('year_to')
                  })
                }
              />
            </section>
            {entity === 'achievement' && (
              <>
                <FacetGroup
                  title="成果类型"
                  values={facets?.type ?? []}
                  selected={selectedTypes}
                  onToggle={(value) => setMulti('type', value)}
                  fallback={workTypes}
                />
                <FacetGroup
                  title="年份分组"
                  values={facets?.year ?? []}
                  selected={yearFrom && yearFrom === yearTo ? [yearFrom] : []}
                  onToggle={applyYearFacet}
                />
                <FacetGroup
                  title="机构"
                  values={facets?.institution_id ?? []}
                  selected={selectedInstitutions}
                  onToggle={(value) => setMulti('institution_id', value)}
                />
                <FacetGroup
                  title="领域"
                  values={facets?.domain_id ?? []}
                  selected={selectedDomains}
                  onToggle={(value) => setMulti('domain_id', value)}
                />
              </>
            )}
            <section>
              <label className="mb-2 block px-2 text-sm font-bold" htmlFor="sort-order">
                排序
              </label>
              <select
                className="w-full rounded-(--radius-sm) border border-line bg-white px-3 py-2"
                id="sort-order"
                value={sort}
                onChange={(event) => update((next) => next.set('sort', event.target.value))}
              >
                <option value="relevance">按相关性</option>
                <option value="year_desc">按年份从新到旧</option>
              </select>
            </section>
            <section>
              <label className="mb-2 block px-2 text-sm font-bold" htmlFor="page-size">
                每页数量
              </label>
              <select
                className="w-full rounded-(--radius-sm) border border-line bg-white px-3 py-2"
                id="page-size"
                value={pageSize}
                onChange={(event) => update((next) => next.set('page_size', event.target.value))}
              >
                {[20, 50, 100].map((size) => (
                  <option key={size} value={size}>
                    {size} 项
                  </option>
                ))}
              </select>
            </section>
          </aside>
          <section className="sample-panel min-w-0" aria-label="检索结果">
            <div className="flex flex-wrap items-center justify-between gap-3 px-6 py-4">
              <h2 className="text-base font-bold" aria-live="polite">
                {result ? (
                  <>
                    共找到 <span className="text-primary">{result.total}</span> 项
                    {entity === 'achievement' ? '成果' : entity === 'scholar' ? '学者' : '机构'}
                  </>
                ) : (
                  '检索结果'
                )}
              </h2>
              <div className="flex items-center gap-4">
                <span className="text-muted">
                  按{sort === 'year_desc' ? '年份从新到旧' : '相关性'}排列
                </span>
                {serialized && (
                  <button
                    className="text-primary hover:underline"
                    onClick={() => setParams(new URLSearchParams())}
                  >
                    清除条件
                  </button>
                )}
              </div>
            </div>
            {result?.visibility_changed && (
              <p
                className="border-t border-amber-200 bg-amber-50 px-6 py-3 text-warning"
                role="status"
              >
                公开范围发生变化，结果与分组数量已按最新资料更新。
              </p>
            )}
            {filterError && (
              <p className="border-t border-line px-6 py-4 text-danger" role="alert">
                {filterError}
              </p>
            )}
            {error && (
              <div className="border-t border-line p-5">
                <ErrorState
                  message={error}
                  onRetry={retrySearch}
                  retryLabel={
                    error.includes('过期') || error.includes('重新检索') ? '重新检索' : '重试'
                  }
                />
              </div>
            )}
            {loading ? <LoadingState label="正在检索公开资料" /> : null}
            {!loading &&
              !error &&
              result?.items.map((item) => {
                const target = resultIdentity(item)
                return (
                  <article
                    key={`${item.entity_type}:${target.href}`}
                    className="border-t border-line px-6 py-5"
                  >
                    <div className="flex items-start gap-3">
                      <span className="mt-1 shrink-0 rounded bg-(--primary-soft) px-2 py-0.5 text-xs font-medium text-primary">
                        {entityTypeLabel(item)}
                      </span>
                      <h3 className="min-w-0 text-lg font-bold text-ink">
                        <Link
                          className="hover:text-primary hover:underline"
                          to={`${target.href}${serialized ? `?${serialized}` : ''}`}
                          onClick={(event) => {
                            if (
                              event.defaultPrevented ||
                              event.button !== 0 ||
                              event.metaKey ||
                              event.altKey ||
                              event.ctrlKey ||
                              event.shiftKey
                            ) {
                              return
                            }
                            event.preventDefault()
                            navigate(`${target.href}${serialized ? `?${serialized}` : ''}`, {
                              state: {
                                returnTo: `${location.pathname}${location.search}`,
                                scrollY: window.scrollY,
                              },
                            })
                          }}
                        >
                          {target.title}
                        </Link>
                      </h3>
                    </div>
                    <p className="mt-2 pl-0 text-muted">{itemSummary(item)}</p>
                  </article>
                )
              })}
            {!loading && !error && result?.items.length === 0 && (
              <p className="border-t border-line p-10 text-center text-muted">
                没有匹配项。当前条件已保留，可以放宽筛选或更换关键词后再检索。
              </p>
            )}
            {!loading && !error && result && (
              <div className="border-t border-line px-6 py-5">
                <nav aria-label="分页" className="flex items-center justify-center gap-4">
                  <Button
                    disabled={page <= 1}
                    onClick={() => setPage(page - 1)}
                    variant="secondary"
                  >
                    上一页
                  </Button>
                  <span aria-live="polite" className="min-w-32 text-center text-sm text-muted">
                    第 {page} 页，共 {pageCount} 页
                  </span>
                  <Button
                    disabled={!result.has_next}
                    onClick={() => setPage(page + 1)}
                    variant="secondary"
                  >
                    下一页
                  </Button>
                </nav>
              </div>
            )}
          </section>
        </div>
      </main>
    </PublicLayout>
  )
}

function SearchForm({
  entity,
  query,
  onSubmit,
}: {
  entity: Entity
  query: string
  onSubmit: (query: string) => void
}) {
  const [api] = useState(() => createAppClient())
  const [draft, setDraft] = useState(query)
  const [suggestions, setSuggestions] = useState<components['schemas']['Suggestions']['items']>([])

  useEffect(() => {
    const cleaned = draft.trim().replace(/\s+/g, ' ')
    if (cleaned.length < 2) return
    const controller = new AbortController()
    const timeout = window.setTimeout(() => {
      void api
        .get('/suggestions', {
          query: { q: cleaned, entity_type: entity, limit: 6 },
          signal: controller.signal,
        })
        .then(({ data }) => setSuggestions(data.items))
        .catch((requestError: unknown) => {
          if (!(requestError instanceof DOMException && requestError.name === 'AbortError')) {
            setSuggestions([])
          }
        })
    }, 180)
    return () => {
      window.clearTimeout(timeout)
      controller.abort()
    }
  }, [api, draft, entity])

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const cleaned = draft.trim().replace(/\s+/g, ' ')
    setDraft(cleaned)
    setSuggestions([])
    onSubmit(cleaned)
  }

  return (
    <form role="search" className="sample-search" onSubmit={submit}>
      <label className="sr-only" htmlFor="public-query">
        关键词或精确标识
      </label>
      <input
        id="public-query"
        className="min-w-0 flex-1"
        type="search"
        value={draft}
        onChange={(event) => {
          setDraft(event.target.value)
          if (event.target.value.trim().replace(/\s+/g, ' ').length < 2) setSuggestions([])
        }}
        aria-label="关键词或精确标识"
        aria-autocomplete="list"
        aria-controls="search-suggestions"
        placeholder="输入成果题名、学者或机构名称"
        maxLength={200}
      />
      <Button type="submit">检索</Button>
      {suggestions.length > 0 && (
        <ul
          className="suggestion-list"
          id="search-suggestions"
          role="listbox"
          aria-label="搜索提示"
        >
          {suggestions.map((item) => (
            <li key={`${item.entity_type}:${item.id}`}>
              <button
                className="w-full px-4 py-2 text-left hover:bg-primary-soft"
                onClick={() => {
                  setDraft(item.label)
                  setSuggestions([])
                }}
                role="option"
                type="button"
              >
                {item.label}
              </button>
            </li>
          ))}
        </ul>
      )}
    </form>
  )
}

function YearRange({
  from,
  to,
  onApply,
}: {
  from: string
  to: string
  onApply: (from: string, to: string) => void
}) {
  const [draftFrom, setDraftFrom] = useState(from)
  const [draftTo, setDraftTo] = useState(to)

  return (
    <form
      className="grid gap-2"
      onSubmit={(event) => {
        event.preventDefault()
        onApply(draftFrom, draftTo)
      }}
    >
      <Input
        label="起始年"
        type="number"
        min={1800}
        max={9999}
        value={draftFrom}
        onChange={(event) => setDraftFrom(event.target.value)}
      />
      <Input
        label="结束年"
        type="number"
        min={1800}
        max={9999}
        value={draftTo}
        onChange={(event) => setDraftTo(event.target.value)}
      />
      <Button type="submit" variant="secondary">
        应用年份
      </Button>
    </form>
  )
}

function FacetGroup<T extends { value: string; label: string }>({
  title,
  values,
  selected,
  onToggle,
  fallback = [],
}: {
  title: string
  values: Bucket[]
  selected: string[]
  onToggle: (value: string) => void
  fallback?: T[]
}) {
  const options = values.length
    ? values
    : fallback.map((item) => ({ key: item.value, label: item.label, count: 0 }))
  return (
    <section>
      <h2 className="mb-2 px-2 text-sm font-bold">{title}</h2>
      {options.length ? (
        <ul className="grid gap-1">
          {options.map((item) => (
            <li key={item.key}>
              <label className="flex cursor-pointer items-center gap-2 rounded px-2 py-1.5 hover:bg-primary-soft">
                <input
                  checked={selected.includes(item.key)}
                  onChange={() => onToggle(item.key)}
                  type="checkbox"
                />
                <span className="min-w-0 flex-1">{item.label}</span>
                <span className="text-xs text-muted">{item.count}</span>
              </label>
            </li>
          ))}
        </ul>
      ) : (
        <p className="px-2 text-sm text-muted">暂无可选项</p>
      )}
    </section>
  )
}
