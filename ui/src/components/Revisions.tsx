import { useMutation } from '@tanstack/react-query'
import { useState } from 'react'
import { useApp } from '../context'
import type { Revision, Service } from '../types'
import { useRefreshService, useRevisions } from './hooks'
import { Badge, Button, Card, cpuLabel, Empty, ErrorNote, memoryLabel, Spinner, Time } from './ui'

/** Every revision of the service; any of them can be rolled back to. */
export function Revisions({ service }: { service: Service }) {
  const { api, canDevelop } = useApp()
  const revisions = useRevisions(service.id)
  const refresh = useRefreshService(service.id)
  const [open, setOpen] = useState<string | null>(null)
  const rollback = useMutation({
    mutationFn: (revision: Revision) => api.rollback(service.id, revision.id),
    onSuccess: refresh,
  })

  return (
    <Card title="Revisions">
      <p className="mb-4 text-sm text-slate-500">
        A revision is an immutable snapshot of image, size, environment variables, secret versions and the add-ons it
        needs. Rolling back deploys the previous image and configuration again, including the secret values it had.
        Data is not rolled back: database migrations a newer version ran stay applied.
      </p>
      <ErrorNote error={rollback.error} />
      {revisions.isPending ? (
        <Spinner />
      ) : revisions.error ? (
        <ErrorNote error={revisions.error} />
      ) : revisions.data.content.length === 0 ? (
        <Empty>No revisions.</Empty>
      ) : (
        <table className="w-full text-left text-sm">
          <thead className="text-xs text-slate-500">
            <tr>
              <th className="pb-2 font-medium">#</th>
              <th className="pb-2 font-medium">Image</th>
              <th className="pb-2 font-medium">Size</th>
              <th className="pb-2 font-medium">Config</th>
              <th className="pb-2 font-medium">Created</th>
              <th className="pb-2" />
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100">
            {revisions.data.content.map((revision) => (
              <RevisionRow
                key={revision.id}
                revision={revision}
                open={open === revision.id}
                onToggle={() => setOpen(open === revision.id ? null : revision.id)}
                action={
                  revision.desired ? null : (
                    <Button
                      disabled={!canDevelop || rollback.isPending}
                      onClick={() => rollback.mutate(revision)}
                      title={canDevelop ? undefined : 'Developers and admins can roll back'}
                    >
                      Roll back to #{revision.number}
                    </Button>
                  )
                }
              />
            ))}
          </tbody>
        </table>
      )}
    </Card>
  )
}

function RevisionRow({
  revision,
  open,
  onToggle,
  action,
}: {
  revision: Revision
  open: boolean
  onToggle: () => void
  action: React.ReactNode
}) {
  const envCount = Object.keys(revision.env).length
  return (
    <>
      <tr className="align-middle">
        <td className="py-2.5 font-medium">
          <div className="flex items-center gap-1.5">
            #{revision.number}
            {revision.desired && <Badge tone="blue">desired</Badge>}
            {revision.live && <Badge tone="green">live</Badge>}
          </div>
        </td>
        <td className="max-w-64 truncate font-mono text-xs">{revision.image}</td>
        <td className="text-xs text-slate-600">
          {cpuLabel(revision.cpu)} · {memoryLabel(revision.memory)}
        </td>
        <td>
          <button type="button" className="text-xs text-indigo-700 hover:underline" onClick={onToggle}>
            {envCount} vars, {revision.secrets.length} secrets
            {revision.needs.length > 0 && `, ${revision.needs.length} add-on${revision.needs.length === 1 ? '' : 's'}`}{' '}
            {open ? '▴' : '▾'}
          </button>
        </td>
        <td className="text-xs text-slate-500">
          <Time value={revision.createdAt} />
        </td>
        <td className="text-right">{action}</td>
      </tr>
      {open && (
        <tr>
          <td colSpan={6} className="bg-slate-50 px-3 py-2">
            <div className="grid gap-1 font-mono text-xs">
              <span className="text-slate-500">
                port {revision.port} · health {revision.healthCheckPath}
              </span>
              {Object.entries(revision.env).map(([name, value]) => (
                <span key={name}>
                  {name}=<span className="text-slate-600">{value}</span>
                </span>
              ))}
              {revision.secrets.map((name) => (
                <span key={name}>
                  {name}=<span className="text-slate-400">•••••• (secret)</span>
                </span>
              ))}
              {revision.needs.map((need) => (
                <span key={need.env}>
                  {need.env}=
                  <span className="text-slate-400">
                    connection string of {need.addon ?? 'a deleted add-on'} ({need.status.toLowerCase()})
                  </span>
                </span>
              ))}
            </div>
          </td>
        </tr>
      )}
    </>
  )
}
