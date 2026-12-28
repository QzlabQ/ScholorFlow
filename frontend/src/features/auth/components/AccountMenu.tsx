import { useId, useRef, useState } from 'react'
import { Link } from 'react-router'
import { ApiError } from '@/api/client'
import { useSession } from '../useSession'

export function AccountMenu() {
  const { account, logout } = useSession()
  const [open, setOpen] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const button = useRef<HTMLButtonElement>(null)
  const id = useId()
  if (!account) return null

  async function signOut(all: boolean) {
    setBusy(true)
    setError('')
    try {
      await logout(all)
    } catch (error) {
      setOpen(true)
      setError(
        error instanceof ApiError
          ? error.message + ' 请求编号 ' + error.requestId
          : '退出失败，请重试。',
      )
    } finally {
      setBusy(false)
    }
  }

  const item =
    'block w-full rounded px-3 py-2 text-left hover:bg-zinc-100 focus-visible:bg-zinc-100'
  return (
    <div
      className="relative text-sm text-[#1f2937]"
      onBlur={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget)) setOpen(false)
      }}
      onKeyDown={(event) => {
        if (event.key === 'Escape') {
          setOpen(false)
          button.current?.focus()
        }
      }}
    >
      <button
        type="button"
        className="flex items-center gap-2 py-2 font-medium hover:text-primary"
        aria-expanded={open}
        aria-controls={open ? id : undefined}
        ref={button}
        onClick={() => setOpen(!open)}
      >
        <span
          aria-hidden="true"
          className="grid size-7 place-items-center rounded-full bg-zinc-100 font-bold text-black"
        >
          {account.login_name[0]?.toUpperCase()}
        </span>
        <span className="max-w-44 truncate">{account.login_name}</span>
        <svg aria-hidden="true" width="14" height="14" viewBox="0 0 14 14" fill="none">
          <path d="M3 5l4 4 4-4" stroke="currentColor" strokeWidth="1.6" />
        </svg>
      </button>
      {open && (
        <div
          className="absolute top-full right-0 z-20 w-52 rounded-lg border border-zinc-200 bg-white p-1.5 shadow-md"
          id={id}
          onClick={(event) => {
            if (event.target instanceof HTMLAnchorElement) setOpen(false)
          }}
        >
          {account.roles.includes('researcher') && (
            <Link className={item} to="/researcher">
              个人工作区
            </Link>
          )}
          {account.roles.some((role) => role !== 'researcher') && (
            <Link className={item} to="/admin">
              管理工作区
            </Link>
          )}
          <Link className={item} to="/researcher/messages">
            个人消息
          </Link>
          <Link className={item} to="/researcher/account">
            个人资料
          </Link>
          <Link className={item} to="/researcher/account#password">
            修改密码
          </Link>
          <hr className="my-1 border-zinc-200" />
          <button className={item} disabled={busy} onClick={() => void signOut(false)}>
            退出当前设备
          </button>
          <button className={item} disabled={busy} onClick={() => void signOut(true)}>
            退出所有设备
          </button>
          {error && (
            <p role="alert" className="px-3 py-2 text-xs text-danger">
              {error}
            </p>
          )}
        </div>
      )}
    </div>
  )
}
