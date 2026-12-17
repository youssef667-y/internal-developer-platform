import type { Deployment } from '../types'
import { useDeployments } from './hooks'
import { Card, DeploymentStatusBadge, Empty, ErrorNote, KindBadge, Spinner, Time } from './ui'

const DOT: Record<Deployment['status'], string> = {
  PENDING: 'bg-slate-300',
  IN_PROGRESS: 'bg-sky-500 animate-pulse',
  SUCCEEDED: 'bg-emerald-500',
  FAILED: 'bg-rose-500',
  ROLLED_BACK: 'bg-amber-500',
}

/** The service's deployments, newest first, as a vertical timeline. */
export function Timeline({
  serviceId,
  settling,
  limit,
  bare,
}: {
  serviceId: string
  settling: boolean
  limit?: number
  bare?: boolean
}) {
  const deployments = useDeployments(serviceId, settling)
  const content = deployments.isPending ? (
    <Spinner />
  ) : deployments.error ? (
    <ErrorNote error={deployments.error} />
  ) : deployments.data.content.length === 0 ? (
    <Empty>No deployments.</Empty>
  ) : (
    <ol className="relative space-y-5 border-l border-slate-200 pl-6">
      {deployments.data.content.slice(0, limit).map((deployment) => (
        <li key={deployment.id} className="relative">
          <span className={`absolute top-1.5 -left-[29px] size-2.5 rounded-full ring-4 ring-white ${DOT[deployment.status]}`} />
          <div className="flex flex-wrap items-center gap-2 text-sm">
            <KindBadge kind={deployment.kind} />
            <span className="font-medium text-slate-900">revision #{deployment.revisionNumber ?? '?'}</span>
            <DeploymentStatusBadge status={deployment.status} />
            <span className="text-xs text-slate-500">
              <Time value={deployment.createdAt} />
            </span>
          </div>
          <p className="mt-1 text-xs text-slate-500">
            {deployment.startedAt ? (
              <>
                started <Time value={deployment.startedAt} />
              </>
            ) : deployment.finishedAt ? (
              'never started'
            ) : (
              'waiting for the reconciler'
            )}
            {deployment.finishedAt && (
              <>
                {' · finished '}
                <Time value={deployment.finishedAt} />
                {deployment.startedAt && ` (${duration(deployment.startedAt, deployment.finishedAt)})`}
              </>
            )}
          </p>
          {deployment.error && (
            <p className="mt-1 rounded bg-rose-50 px-2 py-1 font-mono text-xs text-rose-800">{deployment.error}</p>
          )}
        </li>
      ))}
    </ol>
  )
  return bare ? content : <Card title="Deployments">{content}</Card>
}

function duration(start: string, end: string): string {
  const seconds = Math.max(0, Math.round((new Date(end).getTime() - new Date(start).getTime()) / 1000))
  return seconds < 120 ? `${seconds}s` : `${Math.round(seconds / 60)} min`
}
