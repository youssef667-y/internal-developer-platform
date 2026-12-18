import type { AuditEvent } from '../types'
import { useAudit } from './hooks'
import { Badge, Card, Empty, ErrorNote, Spinner, Time } from './ui'

const DESCRIPTIONS: Record<string, (details: Record<string, unknown>) => string> = {
  'service.create': (d) => `created the service with ${d.image} (${d.replicas} replica${d.replicas === 1 ? '' : 's'})`,
  'service.deploy': (d) => `deployed revision #${d.revision} (${d.image}, ${d.replicas} replica${d.replicas === 1 ? '' : 's'})`,
  'service.rollback': (d) => `rolled back to revision #${d.revision} (${d.image})`,
  'service.delete': () => 'deleted the service',
  'env.replace': (d) => `set environment variables ${list(d.names)} (revision #${d.revision})`,
  'secret.put': (d) => `set secret ${d.name} (revision #${d.revision})`,
  'secret.delete': (d) => `removed secret ${d.name} (revision #${d.revision})`,
  'deployment.succeeded': (d) => `finished rolling out revision #${d.revision}`,
  'deployment.failed': (d) => `could not roll out revision #${d.revision}: ${d.error}`,
  'service.drift_corrected': (d) => `found the service changed outside the platform and restored revision #${d.revision}`,
  'service.deleted': () => 'removed everything the service had in AWS',
}

/** The service's audit log: who asked for what, and what the reconciler concluded. */
export function Activity({ serviceId, settling }: { serviceId: string; settling: boolean }) {
  const audit = useAudit(serviceId, settling)
  return (
    <Card title="Activity">
      {audit.isPending ? (
        <Spinner />
      ) : audit.error ? (
        <ErrorNote error={audit.error} />
      ) : audit.data.content.length === 0 ? (
        <Empty>Nothing recorded yet.</Empty>
      ) : (
        <ul className="divide-y divide-slate-100">
          {audit.data.content.map((event) => (
            <Entry key={event.id} event={event} />
          ))}
        </ul>
      )}
      <p className="mt-4 text-xs text-slate-500">
        Entries cannot be edited or deleted, and never contain secret or variable values.
      </p>
    </Card>
  )
}

function Entry({ event }: { event: AuditEvent }) {
  const describe = DESCRIPTIONS[event.action]
  const failed = event.action === 'deployment.failed'
  return (
    <li className="flex flex-wrap items-baseline gap-x-2 gap-y-1 py-2.5 text-sm">
      <span className="w-36 shrink-0 text-xs text-slate-500">
        <Time value={event.occurredAt} />
      </span>
      {event.actor === 'reconciler' ? (
        <Badge tone={failed ? 'red' : 'violet'}>reconciler</Badge>
      ) : (
        <span className="font-medium text-slate-900">{event.actor}</span>
      )}
      <span className={failed ? 'text-rose-700' : 'text-slate-700'}>
        {describe ? describe(event.details) : event.action}
      </span>
    </li>
  )
}

function list(value: unknown): string {
  return Array.isArray(value) && value.length > 0 ? value.join(', ') : '(none)'
}
