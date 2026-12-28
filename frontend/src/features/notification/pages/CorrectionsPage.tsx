import { useState } from 'react'
import { Link, useSearchParams } from 'react-router'
import { MyCorrections } from '../components/MyCorrections'
import { ReportForm } from '../components/ReportForm'
import { ReceiptLookup } from '../components/ReceiptLookup'
import { correctionLink, uuid, type CorrectionApi } from '../corrections'

const views = {
  report: '提交纠错',
  appeal: '门户归属申诉',
  receipt: '回执查询',
  mine: '我的申请',
}

type PageProps = {
  api: CorrectionApi
  loginName: string | null
  verify: () => Promise<boolean>
}

export function CorrectionsPage({ api, loginName, verify }: PageProps) {
  const [params] = useSearchParams()
  const [checked, setChecked] = useState(false)
  const view = params.get('view')
  const current = view && Object.hasOwn(views, view) ? view : 'report'
  const appeal = current === 'appeal'
  const mine = current === 'mine'
  function destination(key: string) {
    const id = params.get('target_id')
    const version = Number(params.get('expected_version'))
    if (
      (key === 'report' || key === 'appeal') &&
      params.get('target_type') === 'portal' &&
      id &&
      uuid.test(id) &&
      Number.isSafeInteger(version) &&
      version > 0
    )
      return correctionLink({
        target_type: 'portal',
        target_id: id,
        expected_version: version,
        view: key,
      })
    return key === 'report' ? '/corrections' : '/corrections?view=' + key
  }

  return (
    <>
      <div className="flex items-center justify-between">
        <h1 className="text-[26px] font-bold tracking-tight text-ink">纠错与申诉</h1>
        <span className="flex items-center gap-2 text-sm text-muted">
          <svg
            aria-hidden="true"
            viewBox="0 0 24 24"
            width="18"
            height="18"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.6"
          >
            <circle cx="12" cy="8" r="4" />
            <path d="M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2" />
          </svg>
          {loginName ? '当前账号 · ' + loginName : '访客'}
        </span>
      </div>
      <nav
        aria-label="纠错与申诉"
        className="mb-6 mt-3 flex gap-8 border-b border-line [@media(max-height:800px)]:mb-4 [@media(max-height:800px)]:mt-1"
      >
        {Object.entries(views).map(([key, label]) => (
          <Link
            key={key}
            aria-current={key === current ? 'page' : undefined}
            className={`-mb-px border-b-2 py-3 ${key === current ? 'border-primary font-semibold text-primary' : 'border-transparent text-muted hover:text-primary'}`}
            to={destination(key)}
          >
            {label}
          </Link>
        ))}
      </nav>
      {!loginName && (mine || appeal) ? (
        <section className="rounded-xl border border-line bg-white py-14 text-center">
          <h2 className="text-lg font-semibold text-ink">
            {mine ? '请登录后查看本人申请' : '门户归属申诉需要登录'}
          </h2>
          <p className="mt-2 text-muted">
            {mine
              ? '访客可使用提交时取得的回执号和私密凭据查询进度。'
              : '请使用本人的账号登录，再打开需要申诉的学者门户。'}
          </p>
          <div className="mt-5 flex justify-center gap-6 text-primary">
            <Link className="hover:underline" to="/corrections?view=receipt">
              查询访客回执
            </Link>
            <button className="hover:underline" onClick={async () => setChecked(await verify())}>
              已登录，重新核实身份
            </button>
          </div>
          {checked && (
            <p role="status" className="mt-3 text-muted">
              尚未检测到登录账号，请登录后重试。
            </p>
          )}
        </section>
      ) : mine ? (
        <MyCorrections api={api} verify={verify} />
      ) : current === 'receipt' ? (
        <ReceiptLookup api={api} verify={verify} />
      ) : (
        <ReportForm
          key={params.toString()}
          api={api}
          verify={verify}
          params={params}
          signedIn={!!loginName}
          appeal={appeal}
        />
      )}
    </>
  )
}
