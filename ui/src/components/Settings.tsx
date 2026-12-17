import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { useApp } from '../context'
import { links, navigate } from '../router'
import type { Service } from '../types'
import { Button, Card, ErrorNote, Field, Input } from './ui'

export function Settings({ service }: { service: Service }) {
  const { api, canAdmin } = useApp()
  const queryClient = useQueryClient()
  const [confirmation, setConfirmation] = useState('')
  const remove = useMutation({
    mutationFn: () => api.remove(service.id),
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: ['services'] })
      navigate(links.services())
    },
  })

  return (
    <div className="max-w-2xl space-y-6">
      <Card title="Details">
        <dl className="grid grid-cols-[10rem_1fr] gap-y-2 text-sm">
          <dt className="text-slate-500">Service id</dt>
          <dd className="font-mono text-xs">{service.id}</dd>
          <dt className="text-slate-500">Type</dt>
          <dd>{service.type}</dd>
          <dt className="text-slate-500">Created</dt>
          <dd>{new Date(service.createdAt).toLocaleString()}</dd>
        </dl>
      </Card>
      <Card title={<span className="text-rose-700">Delete service</span>}>
        {service.status === 'DELETING' || service.status === 'DELETED' ? (
          <p className="text-sm text-slate-600">This service is being deleted.</p>
        ) : canAdmin ? (
          <div className="space-y-3">
            <p className="text-sm text-slate-600">
              Stops all tasks, removes the load balancer rule and target group, and schedules the service's secrets for
              deletion after a 7-day recovery window. Revisions and deployments are kept as history.
            </p>
            <Field label={`Type ${service.name} to confirm`}>
              <Input value={confirmation} onChange={(e) => setConfirmation(e.target.value)} />
            </Field>
            <ErrorNote error={remove.error} />
            <Button variant="danger" disabled={confirmation !== service.name || remove.isPending} onClick={() => remove.mutate()}>
              {remove.isPending ? 'Deleting…' : 'Delete service'}
            </Button>
          </div>
        ) : (
          <p className="text-sm text-slate-600">Only admins can delete services.</p>
        )}
      </Card>
    </div>
  )
}
