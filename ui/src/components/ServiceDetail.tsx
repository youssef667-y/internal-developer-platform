import { ApiError } from '../api'
import { Activity } from './Activity'
import { links, TABS, type Tab } from '../router'
import { EnvEditor } from './EnvEditor'
import { isSettling, useService } from './hooks'
import { LogsViewer } from './LogsViewer'
import { MetricsButton } from './MetricsButton'
import { Overview } from './Overview'
import { Revisions } from './Revisions'
import { SecretsPanel } from './SecretsPanel'
import { Settings } from './Settings'
import { Timeline } from './Timeline'
import { ErrorNote, ServiceStatusBadge, Spinner } from './ui'

const TAB_LABELS: Record<Tab, string> = {
  overview: 'Overview',
  deployments: 'Deployments',
  revisions: 'Revisions',
  environment: 'Environment',
  secrets: 'Secrets',
  logs: 'Logs',
  activity: 'Activity',
  settings: 'Settings',
}

export function ServiceDetail({ id, tab }: { id: string; tab: Tab }) {
  const service = useService(id)

  if (service.isPending) {
    return <Spinner />
  }
  if (service.error) {
    return (
      <div className="space-y-4">
        <a href={links.services()} className="text-sm text-slate-500 hover:text-slate-900">
          ← Services
        </a>
        <ErrorNote
          error={
            service.error instanceof ApiError && service.error.status === 404
              ? 'This service does not exist, or it belongs to another team.'
              : service.error
          }
        />
      </div>
    )
  }

  const data = service.data
  return (
    <div className="space-y-6">
      <div>
        <a
          href={data.applicationId ? links.application(data.applicationId) : links.services()}
          className="text-sm text-slate-500 hover:text-slate-900"
        >
          ← {data.applicationId ? 'Application' : 'Services'}
        </a>
        <div className="mt-2 flex flex-wrap items-center gap-3">
          <h1 className="text-2xl font-semibold tracking-tight">{data.name}</h1>
          <ServiceStatusBadge status={data.status} />
          {data.url && (
            <a href={data.url} target="_blank" rel="noreferrer" className="text-sm text-indigo-700 hover:underline">
              {data.url.replace(/^https?:\/\//, '')} ↗
            </a>
          )}
          <span className="ml-auto">
            <MetricsButton serviceId={id} />
          </span>
        </div>
      </div>
      <nav className="flex gap-1 overflow-x-auto border-b border-slate-200">
        {TABS.map((candidate) => (
          <a
            key={candidate}
            href={links.service(id, candidate)}
            className={`-mb-px border-b-2 px-3 py-2 text-sm font-medium whitespace-nowrap ${
              candidate === tab
                ? 'border-indigo-600 text-indigo-700'
                : 'border-transparent text-slate-500 hover:border-slate-300 hover:text-slate-800'
            }`}
          >
            {TAB_LABELS[candidate]}
          </a>
        ))}
      </nav>
      {tab === 'overview' && <Overview service={data} />}
      {tab === 'deployments' && <Timeline serviceId={id} settling={isSettling(data)} />}
      {tab === 'revisions' && <Revisions service={data} />}
      {tab === 'environment' && <EnvEditor serviceId={id} />}
      {tab === 'secrets' && <SecretsPanel serviceId={id} />}
      {tab === 'logs' && <LogsViewer serviceId={id} />}
      {tab === 'activity' && <Activity serviceId={id} settling={isSettling(data)} />}
      {tab === 'settings' && <Settings service={data} />}
    </div>
  )
}
