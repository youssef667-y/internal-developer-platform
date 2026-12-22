import type { ButtonHTMLAttributes, InputHTMLAttributes, ReactNode, SelectHTMLAttributes } from 'react'
import { ApiError } from '../api'
import type {
  AddonStatus,
  ApplicationState,
  Condition,
  DeploymentKind,
  DeploymentStatus,
  ServiceStatus,
  SiteStatus,
} from '../types'

type Tone = 'green' | 'blue' | 'amber' | 'red' | 'slate' | 'violet'

const TONES: Record<Tone, string> = {
  green: 'bg-emerald-50 text-emerald-700 ring-emerald-600/20',
  blue: 'bg-sky-50 text-sky-700 ring-sky-600/20',
  amber: 'bg-amber-50 text-amber-800 ring-amber-600/20',
  red: 'bg-rose-50 text-rose-700 ring-rose-600/20',
  slate: 'bg-slate-100 text-slate-600 ring-slate-500/20',
  violet: 'bg-violet-50 text-violet-700 ring-violet-600/20',
}

export function Badge({ tone, children, pulse }: { tone: Tone; children: ReactNode; pulse?: boolean }) {
  return (
    <span
      className={`inline-flex items-center gap-1.5 rounded-md px-2 py-0.5 text-xs font-medium ring-1 ring-inset ${TONES[tone]}`}
    >
      {pulse && <span className="size-1.5 animate-pulse rounded-full bg-current" />}
      {children}
    </span>
  )
}

const SERVICE_TONES: Record<ServiceStatus, Tone> = {
  PENDING: 'slate',
  DEPLOYING: 'blue',
  RUNNING: 'green',
  DEGRADED: 'amber',
  DELETING: 'slate',
  DELETED: 'slate',
}

export function ServiceStatusBadge({ status }: { status: ServiceStatus }) {
  return (
    <Badge tone={SERVICE_TONES[status]} pulse={status === 'DEPLOYING' || status === 'DELETING'}>
      {status.toLowerCase()}
    </Badge>
  )
}

const APPLICATION_TONES: Record<ApplicationState, Tone> = {
  READY: 'green',
  PROGRESSING: 'blue',
  DEGRADED: 'amber',
  EMPTY: 'slate',
  DELETING: 'slate',
  DELETED: 'slate',
}

export function ApplicationStateBadge({ state }: { state: ApplicationState }) {
  return (
    <Badge tone={APPLICATION_TONES[state]} pulse={state === 'PROGRESSING' || state === 'DELETING'}>
      {state.toLowerCase()}
    </Badge>
  )
}

const ADDON_TONES: Record<AddonStatus, Tone> = {
  CREATING: 'blue',
  AVAILABLE: 'green',
  DEGRADED: 'amber',
  DELETING: 'slate',
  DELETED: 'slate',
}

export function AddonStatusBadge({ status }: { status: AddonStatus }) {
  return (
    <Badge tone={ADDON_TONES[status]} pulse={status === 'CREATING' || status === 'DELETING'}>
      {status.toLowerCase()}
    </Badge>
  )
}

const SITE_TONES: Record<SiteStatus, Tone> = {
  CREATING: 'blue',
  DEPLOYING: 'blue',
  LIVE: 'green',
  DEGRADED: 'amber',
  DELETING: 'slate',
  DELETED: 'slate',
}

export function SiteStatusBadge({ status }: { status: SiteStatus }) {
  return (
    <Badge tone={SITE_TONES[status]} pulse={status === 'CREATING' || status === 'DEPLOYING' || status === 'DELETING'}>
      {status.toLowerCase()}
    </Badge>
  )
}

/** Ready, Progressing and Degraded, as the control plane derives them. */
export function ConditionList({ conditions }: { conditions: Condition[] }) {
  return (
    <div className="space-y-2">
      {conditions.map((condition) => (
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
  )
}

const DEPLOYMENT_TONES: Record<DeploymentStatus, Tone> = {
  PENDING: 'slate',
  IN_PROGRESS: 'blue',
  SUCCEEDED: 'green',
  FAILED: 'red',
  ROLLED_BACK: 'amber',
}

export function DeploymentStatusBadge({ status }: { status: DeploymentStatus }) {
  return (
    <Badge tone={DEPLOYMENT_TONES[status]} pulse={status === 'IN_PROGRESS'}>
      {status.replace('_', ' ').toLowerCase()}
    </Badge>
  )
}

const KIND_TONES: Record<DeploymentKind, Tone> = { CREATE: 'violet', DEPLOY: 'blue', ROLLBACK: 'amber', CONFIG: 'slate' }

export function KindBadge({ kind }: { kind: DeploymentKind }) {
  return <Badge tone={KIND_TONES[kind]}>{kind.toLowerCase()}</Badge>
}

type Variant = 'primary' | 'secondary' | 'danger' | 'ghost'

const VARIANTS: Record<Variant, string> = {
  primary: 'bg-indigo-600 text-white shadow-sm hover:bg-indigo-500 disabled:bg-indigo-300',
  secondary: 'bg-white text-slate-700 shadow-sm ring-1 ring-inset ring-slate-300 hover:bg-slate-50 disabled:text-slate-400',
  danger: 'bg-rose-600 text-white shadow-sm hover:bg-rose-500 disabled:bg-rose-300',
  ghost: 'text-slate-600 hover:bg-slate-100 hover:text-slate-900 disabled:text-slate-300',
}

export function Button({
  variant = 'secondary',
  className = '',
  ...props
}: ButtonHTMLAttributes<HTMLButtonElement> & { variant?: Variant }) {
  return (
    <button
      type="button"
      {...props}
      className={`inline-flex shrink-0 items-center justify-center gap-1.5 rounded-md whitespace-nowrap px-3 py-1.5 text-sm font-medium transition-colors disabled:cursor-not-allowed ${VARIANTS[variant]} ${className}`}
    />
  )
}

export function Card({ title, actions, children }: { title?: ReactNode; actions?: ReactNode; children: ReactNode }) {
  return (
    <section className="rounded-lg bg-white shadow-sm ring-1 ring-slate-200">
      {(title || actions) && (
        <header className="flex items-center justify-between gap-4 border-b border-slate-100 px-4 py-3">
          <h2 className="text-sm font-semibold text-slate-900">{title}</h2>
          <div className="flex items-center gap-2">{actions}</div>
        </header>
      )}
      <div className="p-4">{children}</div>
    </section>
  )
}

export function Field({ label, hint, children }: { label: string; hint?: ReactNode; children: ReactNode }) {
  return (
    <label className="block">
      <span className="block text-xs font-medium text-slate-700">{label}</span>
      <div className="mt-1">{children}</div>
      {hint && <span className="mt-1 block text-xs text-slate-500">{hint}</span>}
    </label>
  )
}

const CONTROL =
  'block w-full rounded-md border-0 bg-white px-2.5 py-1.5 text-sm text-slate-900 shadow-sm ring-1 ring-inset ring-slate-300 placeholder:text-slate-400 focus:ring-2 focus:ring-indigo-600 focus:outline-none disabled:bg-slate-50 disabled:text-slate-500'

export function Input({ className = '', ...props }: InputHTMLAttributes<HTMLInputElement>) {
  return <input {...props} className={`${CONTROL} ${className}`} />
}

export function Select({ className = '', ...props }: SelectHTMLAttributes<HTMLSelectElement>) {
  return <select {...props} className={`${CONTROL} ${className}`} />
}

export function ErrorNote({ error }: { error: unknown }) {
  if (!error) {
    return null
  }
  const message = error instanceof Error ? error.message : String(error)
  const code = error instanceof ApiError ? error.code : null
  return (
    <div className="rounded-md bg-rose-50 px-3 py-2 text-sm text-rose-800 ring-1 ring-inset ring-rose-200">
      {code && <span className="mr-2 font-mono text-xs font-semibold">{code}</span>}
      {message}
    </div>
  )
}

export function Notice({ children }: { children: ReactNode }) {
  return (
    <div className="rounded-md bg-sky-50 px-3 py-2 text-sm text-sky-900 ring-1 ring-inset ring-sky-200">{children}</div>
  )
}

export function Empty({ children }: { children: ReactNode }) {
  return <p className="py-6 text-center text-sm text-slate-500">{children}</p>
}

export function Spinner() {
  return <span className="inline-block size-4 animate-spin rounded-full border-2 border-slate-300 border-t-indigo-600" />
}

const RELATIVE = new Intl.RelativeTimeFormat(undefined, { numeric: 'auto' })

export function Time({ value }: { value: string | null }) {
  if (!value) {
    return <span className="text-slate-400">—</span>
  }
  const date = new Date(value)
  const seconds = Math.round((date.getTime() - Date.now()) / 1000)
  const [amount, unit]: [number, Intl.RelativeTimeFormatUnit] =
    Math.abs(seconds) < 60
      ? [seconds, 'second']
      : Math.abs(seconds) < 3600
        ? [Math.round(seconds / 60), 'minute']
        : Math.abs(seconds) < 86400
          ? [Math.round(seconds / 3600), 'hour']
          : [Math.round(seconds / 86400), 'day']
  return (
    <time dateTime={value} title={date.toLocaleString()}>
      {RELATIVE.format(amount, unit)}
    </time>
  )
}

/** Fargate CPU and memory combinations, as the control plane validates them. */
export const FARGATE_SIZES: Record<number, number[]> = {
  256: [512, 1024, 2048],
  512: [1024, 2048, 3072, 4096],
  1024: [2048, 3072, 4096, 5120, 6144, 7168, 8192],
  2048: Array.from({ length: 13 }, (_, i) => 4096 + i * 1024),
  4096: Array.from({ length: 23 }, (_, i) => 8192 + i * 1024),
}

export function cpuLabel(cpu: number): string {
  return `${cpu / 1024} vCPU`
}

export function memoryLabel(memory: number): string {
  return memory < 1024 ? `${memory} MiB` : `${memory / 1024} GiB`
}
