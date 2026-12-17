import { useMutation } from '@tanstack/react-query'
import { useEffect, useState, type FormEvent } from 'react'
import { useApp } from '../context'
import { links } from '../router'
import type { DeployInput, Revision, Service } from '../types'
import { isSettling, useRefreshService, useRevisions } from './hooks'
import { Timeline } from './Timeline'
import { Badge, Button, Card, cpuLabel, ErrorNote, FARGATE_SIZES, Field, Input, memoryLabel, Select } from './ui'

export function Overview({ service }: { service: Service }) {
  const revisions = useRevisions(service.id)
  const desired = revisions.data?.content.find((revision) => revision.desired)

  return (
    <div className="grid gap-6 lg:grid-cols-3">
      <div className="space-y-6 lg:col-span-2">
        <Summary service={service} desired={desired} />
        <Card title="Recent deployments" actions={<a className="text-sm text-indigo-700 hover:underline" href={links.service(service.id, 'deployments')}>All</a>}>
          <Timeline serviceId={service.id} settling={isSettling(service)} limit={4} bare />
        </Card>
      </div>
      <div className="space-y-6">
        {desired && <DeployForm service={service} desired={desired} />}
      </div>
    </div>
  )
}

function Summary({ service, desired }: { service: Service; desired: Revision | undefined }) {
  const reconciled = service.generation === service.observedGeneration
  return (
    <Card title="Status">
      <dl className="grid grid-cols-2 gap-4 text-sm sm:grid-cols-4">
        <Stat label="Replicas" value={`${service.runningReplicas ?? 0} / ${service.replicas}`} />
        <Stat label="Desired revision" value={`#${service.desiredRevisionNumber ?? '—'}`} />
        <Stat label="Live revision" value={service.liveRevisionNumber ? `#${service.liveRevisionNumber}` : 'none yet'} />
        <Stat
          label="Reconciled"
          value={
            reconciled ? (
              <Badge tone="green">generation {service.generation}</Badge>
            ) : (
              <Badge tone="blue" pulse>
                {service.observedGeneration} → {service.generation}
              </Badge>
            )
          }
        />
      </dl>
      {desired && (
        <p className="mt-4 truncate font-mono text-xs text-slate-500">
          {desired.image} · {cpuLabel(desired.cpu)} · {memoryLabel(desired.memory)} · port {desired.port} · health {desired.healthCheckPath}
        </p>
      )}
      <div className="mt-4 space-y-2">
        {service.conditions.map((condition) => (
          <div key={condition.type} className="flex items-start gap-3 text-sm">
            <Badge tone={condition.status === 'True' ? (condition.type === 'Degraded' ? 'amber' : 'green') : 'slate'}>
              {condition.type}: {condition.status}
            </Badge>
            <span className="text-slate-600">
              {condition.reason && <span className="font-mono text-xs text-slate-500">{condition.reason} </span>}
              {condition.message}
            </span>
          </div>
        ))}
      </div>
    </Card>
  )
}

function Stat({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div>
      <dt className="text-xs text-slate-500">{label}</dt>
      <dd className="mt-1 font-medium text-slate-900">{value}</dd>
    </div>
  )
}

/**
 * Deploy is a patch over the desired revision: only changed fields are sent. Changing only the
 * replica count scales the service without a new revision.
 */
function DeployForm({ service, desired }: { service: Service; desired: Revision }) {
  const { api, canDevelop } = useApp()
  const refresh = useRefreshService(service.id)
  const [image, setImage] = useState(desired.image)
  const [cpu, setCpu] = useState(desired.cpu)
  const [memory, setMemory] = useState(desired.memory)
  const [port, setPort] = useState(desired.port)
  const [healthCheckPath, setHealthCheckPath] = useState(desired.healthCheckPath)
  const [replicas, setReplicas] = useState(service.replicas)

  useEffect(() => {
    setImage(desired.image)
    setCpu(desired.cpu)
    setMemory(desired.memory)
    setPort(desired.port)
    setHealthCheckPath(desired.healthCheckPath)
  }, [desired])
  useEffect(() => setReplicas(service.replicas), [service.replicas])

  const changes: DeployInput = {}
  if (image !== desired.image) changes.image = image
  if (cpu !== desired.cpu) changes.cpu = cpu
  if (memory !== desired.memory) changes.memory = memory
  if (port !== desired.port) changes.port = port
  if (healthCheckPath !== desired.healthCheckPath) changes.healthCheckPath = healthCheckPath
  if (replicas !== service.replicas) changes.replicas = replicas
  const changed = Object.keys(changes)
  const scaleOnly = changed.length === 1 && changed[0] === 'replicas'

  const deploy = useMutation({ mutationFn: () => api.deploy(service.id, changes), onSuccess: refresh })
  const redeploy = useMutation({ mutationFn: () => api.deploy(service.id, { image: desired.image }), onSuccess: refresh })
  const rollback = useMutation({ mutationFn: () => api.rollback(service.id), onSuccess: refresh })

  function submit(event: FormEvent) {
    event.preventDefault()
    deploy.mutate()
  }

  const disabled = !canDevelop
  return (
    <>
      <Card title="Deploy">
        <form className="space-y-3" onSubmit={submit}>
          <Field label="Image">
            <Input value={image} disabled={disabled} onChange={(e) => setImage(e.target.value)} />
          </Field>
          <div className="grid grid-cols-2 gap-3">
            <Field label="CPU">
              <Select
                value={cpu}
                disabled={disabled}
                onChange={(e) => {
                  const next = Number(e.target.value)
                  setCpu(next)
                  if (!FARGATE_SIZES[next]?.includes(memory)) setMemory(FARGATE_SIZES[next]![0]!)
                }}
              >
                {Object.keys(FARGATE_SIZES).map((value) => (
                  <option key={value} value={value}>
                    {cpuLabel(Number(value))}
                  </option>
                ))}
              </Select>
            </Field>
            <Field label="Memory">
              <Select value={memory} disabled={disabled} onChange={(e) => setMemory(Number(e.target.value))}>
                {(FARGATE_SIZES[cpu] ?? [memory]).map((value) => (
                  <option key={value} value={value}>
                    {memoryLabel(value)}
                  </option>
                ))}
              </Select>
            </Field>
            <Field label="Port">
              <Input type="number" min={1} max={65535} value={port} disabled={disabled} onChange={(e) => setPort(Number(e.target.value))} />
            </Field>
            <Field label="Replicas">
              <Input type="number" min={1} max={100} value={replicas} disabled={disabled} onChange={(e) => setReplicas(Number(e.target.value))} />
            </Field>
          </div>
          <Field label="Health check path">
            <Input value={healthCheckPath} disabled={disabled} onChange={(e) => setHealthCheckPath(e.target.value)} />
          </Field>
          <ErrorNote error={deploy.error} />
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs text-slate-500">
              {changed.length === 0 ? 'Change a field to deploy.' : scaleOnly ? 'Scales without a new revision.' : `Creates revision #${(service.desiredRevisionNumber ?? 0) + 1}.`}
            </span>
            <Button type="submit" variant="primary" disabled={disabled || changed.length === 0 || deploy.isPending}>
              {deploy.isPending ? 'Deploying…' : scaleOnly ? 'Scale' : 'Deploy'}
            </Button>
          </div>
        </form>
      </Card>
      <Card title="Quick actions">
        <div className="space-y-3">
          <div className="flex items-center justify-between gap-3">
            <p className="text-xs text-slate-500">Roll back to the revision of the last successful deployment before this one.</p>
            <Button disabled={disabled || rollback.isPending} onClick={() => rollback.mutate()}>
              Roll back
            </Button>
          </div>
          <ErrorNote error={rollback.error} />
          <div className="flex items-center justify-between gap-3">
            <p className="text-xs text-slate-500">Deploy the same image again, as a new revision (e.g. to pick up a moved tag).</p>
            <Button disabled={disabled || redeploy.isPending} onClick={() => redeploy.mutate()}>
              Redeploy
            </Button>
          </div>
          <ErrorNote error={redeploy.error} />
          {!canDevelop && <p className="text-xs text-amber-700">Viewers can look but not change anything.</p>}
        </div>
      </Card>
    </>
  )
}
