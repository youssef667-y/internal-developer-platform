import { useQuery } from '@tanstack/react-query'
import { useState } from 'react'
import { useApp } from '../context'
import { links } from '../router'
import type { Service } from '../types'
import { Button, Card, Empty, ErrorNote, ServiceStatusBadge, Spinner, Time } from './ui'

export function ServiceList() {
  const { api, canDevelop } = useApp()
  const [showDeleted, setShowDeleted] = useState(false)
  const services = useQuery({
    queryKey: ['services'],
    queryFn: api.services,
    refetchInterval: (query) =>
      query.state.data?.content.some((s) => s.status === 'DEPLOYING' || s.status === 'DELETING' || s.status === 'PENDING')
        ? 3_000
        : 15_000,
  })

  return (
    <div className="space-y-6">
      <div className="flex items-end justify-between">
        <div>
          <h1 className="text-2xl font-semibold tracking-tight">Services</h1>
          <p className="mt-1 text-sm text-slate-500">Containers your team runs on the platform.</p>
        </div>
        {canDevelop && (
          <a href={links.newService()}>
            <Button variant="primary">New service</Button>
          </a>
        )}
      </div>
      <Card
        title="Your team's services"
        actions={
          <label className="flex items-center gap-1.5 text-sm text-slate-600">
            <input type="checkbox" checked={showDeleted} onChange={(e) => setShowDeleted(e.target.checked)} />
            Show deleted
          </label>
        }
      >
        {services.isPending ? (
          <Spinner />
        ) : services.error ? (
          <ErrorNote error={services.error} />
        ) : visible(services.data.content, showDeleted).length === 0 ? (
          <Empty>No services yet.{canDevelop && ' Register one with “New service”.'}</Empty>
        ) : (
          <table className="w-full text-left text-sm">
            <thead className="text-xs text-slate-500">
              <tr>
                <th className="pb-2 font-medium">Name</th>
                <th className="pb-2 font-medium">Status</th>
                <th className="pb-2 font-medium">Revision</th>
                <th className="pb-2 font-medium">Replicas</th>
                <th className="pb-2 font-medium">URL</th>
                <th className="pb-2 font-medium">Updated</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100">
              {visible(services.data.content, showDeleted).map((service) => (
                <tr key={service.id} className="hover:bg-slate-50">
                  <td className="py-2.5">
                    <a href={links.service(service.id)} className="font-medium text-indigo-700 hover:underline">
                      {service.name}
                    </a>
                  </td>
                  <td>
                    <ServiceStatusBadge status={service.status} />
                  </td>
                  <td className="text-slate-600">
                    #{service.desiredRevisionNumber ?? '—'}
                    {service.liveRevisionNumber !== null && service.liveRevisionNumber !== service.desiredRevisionNumber && (
                      <span className="text-slate-400"> (live #{service.liveRevisionNumber})</span>
                    )}
                  </td>
                  <td className="text-slate-600">
                    {service.runningReplicas ?? 0}/{service.replicas}
                  </td>
                  <td className="max-w-56 truncate">
                    {service.url ? (
                      <a href={service.url} target="_blank" rel="noreferrer" className="text-slate-600 hover:underline">
                        {service.url.replace(/^https?:\/\//, '')}
                      </a>
                    ) : (
                      <span className="text-slate-400">—</span>
                    )}
                  </td>
                  <td className="text-slate-500">
                    <Time value={service.updatedAt} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
    </div>
  )
}

function visible(services: Service[], showDeleted: boolean): Service[] {
  return showDeleted ? services : services.filter((service) => service.status !== 'DELETED')
}
