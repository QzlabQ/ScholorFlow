import { createContext, useContext } from 'react'
import type { Account, createSession } from './session'

type State = Pick<
  ReturnType<typeof createSession>,
  'authenticate' | 'logout' | 'expire' | 'api'
> & {
  account: Account | null
  expired: boolean
  loading: boolean
  checking: boolean
  initialized: boolean
  verify: () => Promise<boolean>
  error: string | null
  retry: () => void
}

export const SessionContext = createContext<State | null>(null)

export function useSession() {
  const session = useContext(SessionContext)
  if (!session) throw new Error('请在 SessionProvider 内使用会话')
  return session
}
