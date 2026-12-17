import { useQuery } from '@tanstack/react-query'
import { useMemo, useState, type ReactNode } from 'react'
import { ApiError, createApi } from './api'
import { displayEmail, signIn, signOut } from './auth'
import { CreateService } from './components/CreateService'
import { ServiceDetail } from './components/ServiceDetail'
import { ServiceList } from './components/ServiceList'
import { Badge, Button, ErrorNote, Spinner } from './components/ui'
import type { AppConfig } from './config'
import { AppContextValue } from './context'
import { links, useRoute } from './router'

export function App({ config, signInError }: { config: AppConfig; signInError: string | null }) {
  const [signedOut, setSignedOut] = useState(false)
  const api = useMemo(() => createApi(config, () => setSignedOut(true)), [config])
  const me = useQuery({ queryKey: ['me'], queryFn: api.me, retry: false, staleTime: 60_000 })
  const route = useRoute()

  if (config.cognito && (signedOut || (me.error instanceof ApiError && me.error.status === 401))) {
    const cognito = config.cognito
    return (
      <Centered>
        <h1 className="text-xl font-semibold">Mini-PaaS</h1>
        <p className="mt-2 text-sm text-slate-600">Sign in with your company account to manage your team's services.</p>
        {signInError && (
          <div className="mt-4">
            <ErrorNote error={signInError} />
          </div>
        )}
        <Button variant="primary" className="mt-6 w-full" onClick={() => void signIn(cognito)}>
          Sign in
        </Button>
      </Centered>
    )
  }
  if (me.isPending) {
    return (
      <Centered>
        <Spinner />
      </Centered>
    )
  }
  if (me.error) {
    const refused = me.error instanceof ApiError && me.error.status === 401
    return (
      <Centered>
        <h1 className="text-lg font-semibold">{refused ? 'The control plane refused this request' : 'Cannot reach the control plane'}</h1>
        <div className="mt-4">
          <ErrorNote error={me.error} />
        </div>
        <p className="mt-4 text-sm text-slate-600">
          {refused
            ? 'It runs with Cognito sign-in, but this UI has no Cognito settings (VITE_COGNITO_DOMAIN and VITE_COGNITO_CLIENT_ID, or /config.json).'
            : 'Start it with .\\gradlew.bat :api:bootRun in warmup/, then reload this page.'}
        </p>
      </Centered>
    )
  }

  const user = me.data
  const canDevelop = user.canAct && (user.role === 'DEVELOPER' || user.role === 'ADMIN')
  const canAdmin = user.canAct && user.role === 'ADMIN'
  return (
    <AppContextValue.Provider value={{ api, config, me: user, canDevelop, canAdmin }}>
      <div className="min-h-screen">
        <header className="border-b border-slate-200 bg-white">
          <div className="mx-auto flex max-w-6xl items-center justify-between gap-4 px-6 py-3">
            <a href={links.services()} className="flex items-center gap-2 font-semibold text-slate-900">
              <span className="size-5 rounded bg-indigo-600" />
              Mini-PaaS
            </a>
            <div className="flex items-center gap-3 text-sm">
              {user.authMode === 'dev' && (
                <Badge tone="amber">dev mode: no sign-in</Badge>
              )}
              {user.tenantName && (
                <span className="text-slate-600">
                  team <span className="font-medium text-slate-900">{user.tenantName}</span>
                </span>
              )}
              {user.role && <Badge tone="violet">{user.role.toLowerCase()}</Badge>}
              <span className="text-slate-500">{displayEmail() ?? user.username}</span>
              {config.cognito && (
                <Button variant="ghost" onClick={() => signOut(config.cognito!)}>
                  Sign out
                </Button>
              )}
            </div>
          </div>
        </header>
        <main className="mx-auto max-w-6xl px-6 py-8">
          {!user.canAct ? (
            <ErrorNote
              error={
                'Your account is not in exactly one team (Cognito group tenant-<name>) with a role (viewer, developer or admin). Ask an operator to add you.'
              }
            />
          ) : route.page === 'new' ? (
            <CreateService />
          ) : route.page === 'service' ? (
            <ServiceDetail id={route.id} tab={route.tab} />
          ) : (
            <ServiceList />
          )}
        </main>
      </div>
    </AppContextValue.Provider>
  )
}

function Centered({ children }: { children: ReactNode }) {
  return (
    <div className="flex min-h-screen items-center justify-center p-6">
      <div className="w-full max-w-md rounded-lg bg-white p-8 text-center shadow-sm ring-1 ring-slate-200">{children}</div>
    </div>
  )
}
