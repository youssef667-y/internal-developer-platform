import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState, type FormEvent } from 'react'
import { ApiError } from '../api'
import { useApp } from '../context'
import { links } from '../router'
import type { AddonStatus, Application, Component, ServiceStatus, SiteStatus } from '../types'
import { isSettlingApplication } from './ApplicationList'
import { archiveProblem } from './SiteDetail'
import {
  AddonStatusBadge,
  ApplicationStateBadge,
  Badge,
  Button,
  Card,
  ConditionList,
  Empty,
  ErrorNote,
  Field,
  Input,
  Notice,
  Select,
  ServiceStatusBadge,
  SiteStatusBadge,
  Spinner,
} from './ui'

/** The monthly price of the one plan, for the form; the API's quota message says the same. */
const SMALL_PLAN = 'db.t4g.micro, 20 GB, PostgreSQL 16, about $15 a month'

export function ApplicationDetail({ id }: { id: string }) {
  const { api } = useApp()
  const application = useQuery({
    queryKey: ['application', id],
    queryFn: () => api.application(id),
    refetchInterval: (query) => (isSettlingApplication(query.state.data) ? 3_000 : 10_000),
  })

  if (application.isPending) {
    return <Spinner />
  }
  if (application.error) {
    return (
      <div className="space-y-4">
        <a href={links.applications()} className="text-sm text-slate-500 hover:text-slate-900">
          ← Applications
        </a>
        <ErrorNote
          error={
            application.error instanceof ApiError && application.error.status === 404
              ? 'This application does not exist, or it belongs to another team.'
              : application.error
          }
        />
      </div>
    )
  }

  const data = application.data
  const active = data.status === 'ACTIVE'
  return (
    <div className="space-y-6">
      <div>
        <a href={links.applications()} className="text-sm text-slate-500 hover:text-slate-900">
          ← Applications
        </a>
        <div className="mt-2 flex flex-wrap items-center gap-3">
          <h1 className="text-2xl font-semibold tracking-tight">{data.name}</h1>
          <ApplicationStateBadge state={data.state} />
        </div>
      </div>
      <div className="grid gap-6 lg:grid-cols-3">
        <div className="space-y-6 lg:col-span-2">
          <Card title="Status">
            <ConditionList conditions={data.conditions} />
          </Card>
          <Components application={data} />
          {data.finalSnapshots.length > 0 && <FinalSnapshots application={data} />}
        </div>
        <div className="space-y-6">
          {active && <AddDatabase application={data} />}
          {active && <AddSite application={data} />}
          <DeleteApplication application={data} />
        </div>
      </div>
    </div>
  )
}

function Components({ application }: { application: Application }) {
  const { canDevelop } = useApp()
  const active = application.status === 'ACTIVE'
  return (
    <Card
      title="Components"
      actions={
        active &&
        canDevelop && (
          <a href={links.newApplicationService(application.id)}>
            <Button>Add service</Button>
          </a>
        )
      }
    >
      {application.components.length === 0 ? (
        <Empty>
          {active ? 'Nothing yet. Add a database, then a service that needs it.' : 'Nothing is left in this application.'}
        </Empty>
      ) : (
        <table className="w-full text-left text-sm">
          <thead className="text-xs text-slate-500">
            <tr>
              <th className="pb-2 font-medium">Name</th>
              <th className="pb-2 font-medium">Kind</th>
              <th className="pb-2 font-medium">Status</th>
              <th className="pb-2 font-medium">Details</th>
              <th className="pb-2" />
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100">
            {application.components.map((component) => (
              <ComponentRow key={component.id} component={component} />
            ))}
          </tbody>
        </table>
      )}
      <p className="mt-4 text-xs text-slate-500">
        Sites are frontends served by CloudFront from S3; their /api/* calls go to the service chosen for them.
        Services start only once every database they need is available. Apply schema changes from the service itself
        at startup (Flyway, Liquibase, Alembic…): a rollback brings back the previous image and configuration, not the
        previous data.
      </p>
    </Card>
  )
}

function ComponentRow({ component }: { component: Component }) {
  const [deleting, setDeleting] = useState(false)
  const service = component.kind === 'service'
  const site = component.kind === 'site'
  const addon = component.kind === 'addon'
  const page = service ? links.service(component.id) : site ? links.site(component.id) : null
  return (
    <>
      <tr className="align-top">
        <td className="py-2.5 font-medium">
          {page ? (
            <a href={page} className="text-indigo-700 hover:underline">
              {component.name}
            </a>
          ) : (
            component.name
          )}
        </td>
        <td className="py-2.5">
          <Badge tone={service ? 'violet' : site ? 'green' : 'blue'}>{service ? 'service' : site ? 'site' : 'postgres'}</Badge>
        </td>
        <td className="py-2.5">
          {service ? (
            <ServiceStatusBadge status={component.status as ServiceStatus} />
          ) : site ? (
            <SiteStatusBadge status={component.status as SiteStatus} />
          ) : (
            <AddonStatusBadge status={component.status as AddonStatus} />
          )}
        </td>
        <td className="py-2.5 text-xs text-slate-600">
          {component.needs && component.needs.length > 0 && (
            <div className="font-mono">
              {component.needs.map((need) => (
                <div key={need.env}>
                  {need.env} ← {need.addon ?? 'deleted add-on'}
                </div>
              ))}
            </div>
          )}
          {site && component.api && <div className="font-mono">/api/* → {component.api}</div>}
          {component.url && (
            <a href={component.url} target="_blank" rel="noreferrer" className="hover:underline">
              {component.url.replace(/^https?:\/\//, '')} ↗
            </a>
          )}
          {component.message && <div className={component.ready ? '' : 'text-amber-800'}>{component.message}</div>}
        </td>
        <td className="py-2.5 text-right">
          {addon && component.status !== 'DELETING' && component.status !== 'DELETED' && (
            <Button variant="ghost" onClick={() => setDeleting(!deleting)}>
              {deleting ? 'Cancel' : 'Delete'}
            </Button>
          )}
        </td>
      </tr>
      {deleting && (
        <tr>
          <td colSpan={5} className="bg-rose-50/50 px-3 py-3">
            <DeleteDatabase component={component} onDone={() => setDeleting(false)} />
          </td>
        </tr>
      )}
    </>
  )
}

function FinalSnapshots({ application }: { application: Application }) {
  return (
    <Card title="Final snapshots">
      <p className="mb-3 text-sm text-slate-600">
        The data of each deleted database. The platform never deletes these; an operator can restore one into a new
        database. Snapshot storage is billed per GB-month.
      </p>
      <table className="w-full text-left text-sm">
        <thead className="text-xs text-slate-500">
          <tr>
            <th className="pb-2 font-medium">Database</th>
            <th className="pb-2 font-medium">Snapshot</th>
            <th className="pb-2 font-medium" />
          </tr>
        </thead>
        <tbody className="divide-y divide-slate-100">
          {application.finalSnapshots.map((kept) => (
            <tr key={kept.snapshot}>
              <td className="py-2 font-medium">{kept.addon}</td>
              <td className="py-2 font-mono text-xs">{kept.snapshot}</td>
              <td className="py-2 text-right">
                {kept.taken ? <Badge tone="green">kept</Badge> : <Badge tone="blue" pulse>being taken</Badge>}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </Card>
  )
}

function AddDatabase({ application }: { application: Application }) {
  const { api, canDevelop } = useApp()
  const queryClient = useQueryClient()
  const [name, setName] = useState('')
  const create = useMutation({
    mutationFn: () => api.createAddon(application.id, name),
    onSuccess: () => {
      setName('')
      void queryClient.invalidateQueries({ queryKey: ['application', application.id] })
      void queryClient.invalidateQueries({ queryKey: ['applications'] })
    },
  })

  function submit(event: FormEvent) {
    event.preventDefault()
    create.mutate()
  }

  return (
    <Card title="Add a PostgreSQL database">
      {canDevelop ? (
        <form className="space-y-3" onSubmit={submit}>
          <Field label="Name" hint="Inside PostgreSQL the database is app_<name>, with _ for -.">
            <Input
              required
              value={name}
              pattern="[a-z](-?[a-z0-9])*"
              maxLength={40}
              placeholder="db"
              onChange={(e) => setName(e.target.value)}
            />
          </Field>
          <p className="text-xs text-slate-500">
            Plan <span className="font-medium text-slate-700">small</span>: {SMALL_PLAN}, private and encrypted, with
            daily backups. Creating it takes several minutes. Services receive its connection string as a secret; nobody
            needs to see the password.
          </p>
          <ErrorNote error={create.error} />
          <div className="flex justify-end">
            <Button type="submit" variant="primary" disabled={create.isPending}>
              {create.isPending ? 'Adding…' : 'Add database'}
            </Button>
          </div>
        </form>
      ) : (
        <p className="text-sm text-slate-600">Developers and admins can add databases.</p>
      )}
    </Card>
  )
}

function AddSite({ application }: { application: Application }) {
  const { api, canDevelop } = useApp()
  const queryClient = useQueryClient()
  const [name, setName] = useState('')
  const [service, setService] = useState('')
  const [file, setFile] = useState<File | null>(null)
  const [inputKey, setInputKey] = useState(0)
  const services = application.components.filter(
    (component) => component.kind === 'service' && component.status !== 'DELETING' && component.status !== 'DELETED',
  )
  const create = useMutation({
    mutationFn: (archive: File) => api.createSite(application.id, name, service || null, archive),
    onSuccess: () => {
      setName('')
      setService('')
      setFile(null)
      setInputKey((key) => key + 1)
      void queryClient.invalidateQueries({ queryKey: ['application', application.id] })
      void queryClient.invalidateQueries({ queryKey: ['applications'] })
    },
  })
  const problem = archiveProblem(file)

  function submit(event: FormEvent) {
    event.preventDefault()
    if (file && !problem) create.mutate(file)
  }

  return (
    <Card title="Add a static site">
      {canDevelop ? (
        <form className="space-y-3" onSubmit={submit}>
          <Field label="Name">
            <Input
              required
              value={name}
              pattern="[a-z](-?[a-z0-9])*"
              maxLength={40}
              placeholder="web"
              onChange={(e) => setName(e.target.value)}
            />
          </Field>
          <Field label="API service" hint="Calls to /api/... on the site reach this service without the /api prefix.">
            <Select value={service} onChange={(e) => setService(e.target.value)}>
              <option value="">none</option>
              {services.map((component) => (
                <option key={component.id} value={component.name}>
                  {component.name}
                </option>
              ))}
            </Select>
          </Field>
          <Field label="Build (.zip)" hint="Your build folder zipped, e.g. dist/: index.html at its root, at most 25 MB.">
            <Input
              key={inputKey}
              required
              type="file"
              accept=".zip,application/zip"
              onChange={(e) => setFile(e.target.files?.[0] ?? null)}
            />
          </Field>
          {problem && <p className="text-sm text-amber-800">{problem}</p>}
          <p className="text-xs text-slate-500">
            Served over HTTPS by its own CloudFront distribution, which takes about 5 minutes to create. At most 3 sites
            per team.
          </p>
          <ErrorNote error={create.error} />
          <div className="flex justify-end">
            <Button type="submit" variant="primary" disabled={!file || !!problem || create.isPending}>
              {create.isPending ? 'Uploading…' : 'Add site'}
            </Button>
          </div>
        </form>
      ) : (
        <p className="text-sm text-slate-600">Developers and admins can add sites.</p>
      )}
    </Card>
  )
}

function DeleteDatabase({ component, onDone }: { component: Component; onDone: () => void }) {
  const { api, canAdmin } = useApp()
  const queryClient = useQueryClient()
  const [confirmation, setConfirmation] = useState('')
  const remove = useMutation({
    mutationFn: () => api.deleteAddon(component.id, confirmation),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: ['application'] })
      void queryClient.invalidateQueries({ queryKey: ['applications'] })
      onDone()
    },
  })
  if (!canAdmin) {
    return <p className="text-sm text-slate-600">Only admins can delete databases.</p>
  }
  return (
    <div className="space-y-3">
      <p className="text-sm text-slate-700">
        The platform takes a final snapshot, then deletes the database. The snapshot is kept (storage is billed) and is
        the only way to get the data back. A database that a service still needs cannot be deleted: deploy the service
        without it first.
      </p>
      <Field label={`Type ${component.name} to confirm`}>
        <Input value={confirmation} onChange={(e) => setConfirmation(e.target.value)} />
      </Field>
      <ErrorNote error={remove.error} />
      <Button
        variant="danger"
        disabled={confirmation !== component.name || remove.isPending}
        onClick={() => remove.mutate()}
      >
        {remove.isPending ? 'Deleting…' : 'Delete database'}
      </Button>
    </div>
  )
}

function DeleteApplication({ application }: { application: Application }) {
  const { api, canAdmin } = useApp()
  const queryClient = useQueryClient()
  const [confirmation, setConfirmation] = useState('')
  const remove = useMutation({
    mutationFn: () => api.deleteApplication(application.id, confirmation),
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: ['applications'] })
      await queryClient.invalidateQueries({ queryKey: ['application', application.id] })
      await queryClient.invalidateQueries({ queryKey: ['services'] })
    },
  })
  if (application.status !== 'ACTIVE') {
    return (
      <Card title={<span className="text-rose-700">Delete application</span>}>
        <Notice>
          {application.status === 'DELETED'
            ? 'This application was deleted. Its databases were deleted with final snapshots, which are kept.'
            : 'Deleting: services first, then each database once nothing needs it, with a final snapshot.'}
        </Notice>
      </Card>
    )
  }
  return (
    <Card title={<span className="text-rose-700">Delete application</span>}>
      {canAdmin ? (
        <div className="space-y-3">
          <p className="text-sm text-slate-600">
            Deletes every site and service of the application first, then every database, each with a final snapshot
            that is kept. Revisions, deployments and the audit trail are kept as history.
          </p>
          <Field label={`Type ${application.name} to confirm`}>
            <Input value={confirmation} onChange={(e) => setConfirmation(e.target.value)} />
          </Field>
          <ErrorNote error={remove.error} />
          <Button
            variant="danger"
            disabled={confirmation !== application.name || remove.isPending}
            onClick={() => remove.mutate()}
          >
            {remove.isPending ? 'Deleting…' : 'Delete application'}
          </Button>
        </div>
      ) : (
        <p className="text-sm text-slate-600">Only admins can delete applications.</p>
      )}
    </Card>
  )
}
