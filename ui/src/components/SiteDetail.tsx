import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState, type FormEvent } from 'react'
import { ApiError } from '../api'
import { useApp } from '../context'
import { links } from '../router'
import type { Site } from '../types'
import { Badge, Button, Card, ErrorNote, Field, Input, Notice, SiteStatusBadge, Spinner, Time } from './ui'

/** Uploads above this are refused by the API (413); checking first saves a slow upload. */
export const MAX_UPLOAD_BYTES = 25 * 1024 * 1024

export function isSettlingSite(site: Site | undefined): boolean {
  return !!site && (site.status === 'CREATING' || site.status === 'DEPLOYING' || site.status === 'DELETING')
}

export function sizeLabel(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

/** A zip archive that fits the upload limit, or why not. */
export function archiveProblem(file: File | null): string | null {
  if (!file) return null
  if (!file.name.toLowerCase().endsWith('.zip')) return 'Choose a .zip file: your build folder, zipped.'
  if (file.size > MAX_UPLOAD_BYTES) return `The file is ${sizeLabel(file.size)}; the limit is 25 MB.`
  return null
}

export function SiteDetail({ id }: { id: string }) {
  const { api } = useApp()
  const site = useQuery({
    queryKey: ['site', id],
    queryFn: () => api.site(id),
    refetchInterval: (query) => (isSettlingSite(query.state.data) ? 3_000 : 15_000),
  })

  if (site.isPending) {
    return <Spinner />
  }
  if (site.error) {
    return (
      <div className="space-y-4">
        <a href={links.applications()} className="text-sm text-slate-500 hover:text-slate-900">
          ← Applications
        </a>
        <ErrorNote
          error={
            site.error instanceof ApiError && site.error.status === 404
              ? 'This site does not exist, or it belongs to another team.'
              : site.error
          }
        />
      </div>
    )
  }

  const data = site.data
  const deleting = data.status === 'DELETING' || data.status === 'DELETED'
  return (
    <div className="space-y-6">
      <div>
        <a href={links.application(data.applicationId)} className="text-sm text-slate-500 hover:text-slate-900">
          ← Application
        </a>
        <div className="mt-2 flex flex-wrap items-center gap-3">
          <h1 className="text-2xl font-semibold tracking-tight">{data.name}</h1>
          <SiteStatusBadge status={data.status} />
          <Badge tone="violet">static site</Badge>
        </div>
        {data.url && !deleting && (
          <a href={data.url} target="_blank" rel="noreferrer" className="mt-1 inline-block text-sm text-indigo-700 hover:underline">
            {data.url.replace(/^https:\/\//, '')} ↗
          </a>
        )}
      </div>
      <div className="grid gap-6 lg:grid-cols-3">
        <div className="space-y-6 lg:col-span-2">
          <Card title="Status">
            <dl className="grid grid-cols-[10rem_1fr] gap-y-2 text-sm">
              <dt className="text-slate-500">Serving</dt>
              <dd>{data.liveRevision ? `build #${data.liveRevision}` : 'nothing yet'}</dd>
              <dt className="text-slate-500">Desired</dt>
              <dd>{data.desiredRevision ? `build #${data.desiredRevision}` : '—'}</dd>
              <dt className="text-slate-500">/api/*</dt>
              <dd>
                {data.api ? (
                  <>
                    service <span className="font-medium">{data.api}</span>, without the /api prefix
                  </>
                ) : (
                  'not routed: the site has no API service'
                )}
              </dd>
            </dl>
            {data.message && (
              <p className={`mt-3 text-sm ${data.status === 'DEGRADED' ? 'text-amber-800' : 'text-slate-600'}`}>
                {data.message}
              </p>
            )}
          </Card>
          <Builds site={data} />
        </div>
        <div className="space-y-6">
          {!deleting && <UploadBuild site={data} />}
          <DeleteSite site={data} />
        </div>
      </div>
    </div>
  )
}

function Builds({ site }: { site: Site }) {
  const { api, canDevelop } = useApp()
  const queryClient = useQueryClient()
  const rollback = useMutation({
    mutationFn: (revision: number) => api.rollbackSite(site.id, revision),
    onSuccess: (updated) => {
      queryClient.setQueryData(['site', site.id], updated)
      void queryClient.invalidateQueries({ queryKey: ['application', site.applicationId] })
    },
  })
  const active = site.status !== 'DELETING' && site.status !== 'DELETED'
  return (
    <Card title="Builds">
      <table className="w-full text-left text-sm">
        <thead className="text-xs text-slate-500">
          <tr>
            <th className="pb-2 font-medium">#</th>
            <th className="pb-2 font-medium">Files</th>
            <th className="pb-2 font-medium">Uploaded</th>
            <th className="pb-2 font-medium" />
            <th className="pb-2" />
          </tr>
        </thead>
        <tbody className="divide-y divide-slate-100">
          {site.revisions.map((revision) => (
            <tr key={revision.number}>
              <td className="py-2 font-medium">{revision.number}</td>
              <td className="py-2 text-slate-600">
                {revision.files} · {sizeLabel(revision.bytes)}
              </td>
              <td className="py-2 text-slate-600">
                <Time value={revision.createdAt} /> by {revision.createdBy}
              </td>
              <td className="py-2">
                {revision.live && <Badge tone="green">live</Badge>}{' '}
                {revision.desired && !revision.live && (
                  <Badge tone="blue" pulse>
                    deploying
                  </Badge>
                )}
              </td>
              <td className="py-2 text-right">
                {active && canDevelop && !revision.desired && (
                  <Button variant="ghost" disabled={rollback.isPending} onClick={() => rollback.mutate(revision.number)}>
                    Serve again
                  </Button>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <ErrorNote error={rollback.error} />
      <p className="mt-4 text-xs text-slate-500">
        Every build stays stored until the site is deleted, so serving an earlier one again uploads nothing: CloudFront
        switches to it and clears its cache, in a minute or two.
      </p>
    </Card>
  )
}

function UploadBuild({ site }: { site: Site }) {
  const { api, canDevelop } = useApp()
  const queryClient = useQueryClient()
  const [file, setFile] = useState<File | null>(null)
  const [inputKey, setInputKey] = useState(0)
  const deploy = useMutation({
    mutationFn: (archive: File) => api.deploySite(site.id, archive),
    onSuccess: (updated) => {
      setFile(null)
      setInputKey((key) => key + 1)
      queryClient.setQueryData(['site', site.id], updated)
      void queryClient.invalidateQueries({ queryKey: ['application', site.applicationId] })
    },
  })
  const problem = archiveProblem(file)

  function submit(event: FormEvent) {
    event.preventDefault()
    if (file && !problem) deploy.mutate(file)
  }

  return (
    <Card title="Upload a new build">
      {canDevelop ? (
        <form className="space-y-3" onSubmit={submit}>
          <Field label="Build (.zip)" hint="Your build folder zipped, e.g. dist/: index.html at its root, at most 25 MB.">
            <Input key={inputKey} type="file" accept=".zip,application/zip" onChange={(e) => setFile(e.target.files?.[0] ?? null)} />
          </Field>
          {problem && <p className="text-sm text-amber-800">{problem}</p>}
          <ErrorNote error={deploy.error} />
          <div className="flex justify-end">
            <Button type="submit" variant="primary" disabled={!file || !!problem || deploy.isPending}>
              {deploy.isPending ? 'Uploading…' : 'Deploy'}
            </Button>
          </div>
        </form>
      ) : (
        <p className="text-sm text-slate-600">Developers and admins can deploy builds.</p>
      )}
    </Card>
  )
}

function DeleteSite({ site }: { site: Site }) {
  const { api, canAdmin } = useApp()
  const queryClient = useQueryClient()
  const [confirmation, setConfirmation] = useState('')
  const remove = useMutation({
    mutationFn: () => api.deleteSite(site.id, confirmation),
    onSuccess: (updated) => {
      queryClient.setQueryData(['site', site.id], updated)
      void queryClient.invalidateQueries({ queryKey: ['application', site.applicationId] })
      void queryClient.invalidateQueries({ queryKey: ['applications'] })
    },
  })
  if (site.status === 'DELETING' || site.status === 'DELETED') {
    return (
      <Card title={<span className="text-rose-700">Delete site</span>}>
        <Notice>
          {site.status === 'DELETED'
            ? 'This site was deleted, with its distribution and every build.'
            : 'Deleting: CloudFront disables the distribution first, which takes several minutes, then the builds go.'}
        </Notice>
      </Card>
    )
  }
  return (
    <Card title={<span className="text-rose-700">Delete site</span>}>
      {canAdmin ? (
        <div className="space-y-3">
          <p className="text-sm text-slate-600">
            Deletes the CloudFront distribution, then every build. The address stops working and is not reused.
          </p>
          <Field label={`Type ${site.name} to confirm`}>
            <Input value={confirmation} onChange={(e) => setConfirmation(e.target.value)} />
          </Field>
          <ErrorNote error={remove.error} />
          <Button variant="danger" disabled={confirmation !== site.name || remove.isPending} onClick={() => remove.mutate()}>
            {remove.isPending ? 'Deleting…' : 'Delete site'}
          </Button>
        </div>
      ) : (
        <p className="text-sm text-slate-600">Only admins can delete sites.</p>
      )}
    </Card>
  )
}
