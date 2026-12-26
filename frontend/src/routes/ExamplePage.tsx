import { Link, useSearchParams } from 'react-router'
import { PublicLayout } from '@/layouts/PublicLayout'
import './ExamplePage.css'

const samples = [
  {
    title: '面向学术文献的知识图谱构建与检索方法',
    authors: '林晓宁、陈之远',
    year: 2026,
    kind: '论文',
    source: '数字图书馆研究',
  },
  {
    title: '跨学科科研合作网络的演化与社区发现',
    authors: '周云、宋明哲',
    year: 2025,
    kind: '论文',
    source: '科学计量与评价',
  },
  {
    title: '一种基于图结构的文献关联检索方法',
    authors: '陈之远、许晴',
    year: 2025,
    kind: '专利',
    source: '青禾大学',
  },
  {
    title: '开放学术数据的组织与共享',
    authors: '林晓宁',
    year: 2024,
    kind: '专著',
    source: '青禾大学出版社',
  },
]

const kinds = [...new Set(samples.map((sample) => sample.kind))]

export function ExamplePage() {
  const [params, setParams] = useSearchParams()
  const query = params.get('q')?.trim() ?? ''
  const kind = params.get('kind') ?? ''
  const matches = samples.filter(
    (item) => item.title.includes(query) || item.authors.includes(query),
  )
  const results = matches.filter((item) => !kind || item.kind === kind)

  function update(key: 'kind' | 'q', value: string) {
    const next = new URLSearchParams(params)
    if (value) next.set(key, value)
    else next.delete(key)
    setParams(next)
  }

  return (
    <PublicLayout>
      <main>
        <section className="search-banner">
          <div className="shell relative">
            <h1 className="mb-5 text-[32px] font-bold tracking-wide text-ink">学术成果检索</h1>
            <form
              role="search"
              className="sample-search"
              onSubmit={(event) => {
                event.preventDefault()
                const value = new FormData(event.currentTarget).get('q')
                if (typeof value === 'string') update('q', value.trim())
              }}
            >
              <svg
                aria-hidden="true"
                width="22"
                height="22"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="2"
              >
                <circle cx="10" cy="10" r="7" />
                <path d="m15 15 6 6" />
              </svg>
              <input
                key={params.toString()}
                className="min-w-0 flex-1"
                type="search"
                name="q"
                defaultValue={query}
                aria-label="题名或作者"
                placeholder="输入成果题名或作者姓名"
              />
              <button type="submit">检索</button>
            </form>
          </div>
        </section>
        <div className="shell mt-6 grid grid-cols-[254px_1fr] items-start gap-6 pb-12">
          <aside className="sample-panel p-4" aria-label="筛选成果">
            <h2 className="mb-3 px-3 text-base font-bold">成果类型</h2>
            {['', ...kinds].map((value) => (
              <button
                key={value}
                className="kind-option"
                aria-pressed={value === kind}
                onClick={() => update('kind', value)}
              >
                {value || '全部类型'}
                <span>
                  {value ? matches.filter((item) => item.kind === value).length : matches.length}
                </span>
              </button>
            ))}
          </aside>
          <section className="sample-panel" aria-label="检索结果">
            <div className="flex items-center justify-between px-6 py-4">
              <h2 className="text-base font-bold" aria-live="polite">
                共找到 <span className="text-primary">{results.length}</span> 项成果
                <span className="ml-3 text-xs font-normal text-muted">示例数据</span>
              </h2>
              {query || kind ? (
                <Link className="text-primary hover:underline" to="/">
                  清除条件
                </Link>
              ) : (
                <span className="text-muted">按年份从新到旧排列</span>
              )}
            </div>
            {results.map((item) => (
              <article key={item.title} className="border-t border-line px-6 py-5">
                <div className="flex items-center gap-3">
                  <span className="rounded bg-(--primary-soft) px-2 py-0.5 text-xs font-medium text-primary">
                    {item.kind}
                  </span>
                  <h3 className="text-lg font-bold text-ink">{item.title}</h3>
                </div>
                <p className="mt-2 text-muted">
                  {item.authors} · {item.source} · {item.year} 年
                </p>
              </article>
            ))}
            {results.length === 0 && (
              <p className="border-t border-line p-10 text-center text-muted">
                没有符合条件的成果，请更换关键词或清除筛选条件。
              </p>
            )}
          </section>
        </div>
      </main>
    </PublicLayout>
  )
}
