// Shapes of the control plane's JSON responses (see /v3/api-docs).

export type Role = 'VIEWER' | 'DEVELOPER' | 'ADMIN'

export interface Me {
  username: string
  tenantId: string | null
  tenantName: string | null
  role: Role | null
  canAct: boolean
  authMode: 'dev' | 'cognito'
}

export type ServiceStatus = 'PENDING' | 'DEPLOYING' | 'RUNNING' | 'DEGRADED' | 'DELETING' | 'DELETED'

export interface Condition {
  type: string
  status: 'True' | 'False' | 'Unknown'
  reason: string | null
  message: string | null
}

export interface Service {
  id: string
  tenantId: string
  /** The application the service belongs to, if any (Phase 3). */
  applicationId: string | null
  name: string
  type: string
  status: ServiceStatus
  desiredRevisionId: string | null
  desiredRevisionNumber: number | null
  liveRevisionNumber: number | null
  replicas: number
  generation: number
  observedGeneration: number
  url: string | null
  runningReplicas: number | null
  conditions: Condition[]
  createdAt: string
  updatedAt: string
}

export type DeploymentKind = 'CREATE' | 'DEPLOY' | 'ROLLBACK' | 'CONFIG'
export type DeploymentStatus = 'PENDING' | 'IN_PROGRESS' | 'SUCCEEDED' | 'FAILED' | 'ROLLED_BACK'

export interface Deployment {
  id: string
  serviceId: string
  revisionId: string
  revisionNumber: number | null
  kind: DeploymentKind
  status: DeploymentStatus
  startedAt: string | null
  finishedAt: string | null
  error: string | null
  createdAt: string
}

export interface Revision {
  id: string
  serviceId: string
  number: number
  image: string
  cpu: number
  memory: number
  port: number
  healthCheckPath: string
  env: Record<string, string>
  secrets: string[]
  /** The add-ons whose connection string this revision receives, by environment variable. */
  needs: NeedView[]
  desired: boolean
  live: boolean
  createdAt: string
}

export interface AuditEvent {
  id: string
  occurredAt: string
  /** A user name, or "reconciler" for what the platform concluded on its own. */
  actor: string
  action: string
  serviceId: string | null
  applicationId?: string | null
  addonId?: string | null
  details: Record<string, unknown>
}

export interface Page<T> {
  content: T[]
  page: { size: number; number: number; totalElements: number; totalPages: number }
}

export interface Env {
  serviceId: string
  revisionNumber: number
  env: Record<string, string>
}

export interface Secrets {
  serviceId: string
  revisionNumber: number
  secrets: { name: string; updatedAt: string }[]
}

export interface LogLine {
  timestamp: string
  message: string
  taskId: string
}

export interface Logs {
  serviceId: string
  start: string
  end: string
  lines: LogLine[]
  nextToken: string | null
}

export interface CreateServiceInput {
  name: string
  image: string
  cpu: number
  memory: number
  port: number
  healthCheckPath: string
  replicas: number
  env?: Record<string, string>
  applicationId?: string
  needs?: AddonNeed[]
}

/** A service's need for an add-on: its connection string arrives in env (default DATABASE_URL). */
export interface AddonNeed {
  addon: string
  env?: string
}

export interface NeedView {
  /** The add-on's name; null once it has been deleted. */
  addon: string | null
  env: string
  addonId: string
  status: AddonStatus
}

export type AddonStatus = 'CREATING' | 'AVAILABLE' | 'DEGRADED' | 'DELETING' | 'DELETED'

export interface Addon {
  id: string
  applicationId: string
  name: string
  type: 'postgres'
  plan: string
  status: AddonStatus
  /** host:port, once the database exists. Credentials never leave Secrets Manager. */
  endpoint: string | null
  /** Set when deletion is requested: the snapshot kept after the database is gone. */
  finalSnapshot: string | null
  message: string | null
  neededBy: string[]
  createdAt: string
  updatedAt: string
}

export type ApplicationState = 'READY' | 'PROGRESSING' | 'DEGRADED' | 'EMPTY' | 'DELETING' | 'DELETED'

export type SiteStatus = 'CREATING' | 'DEPLOYING' | 'LIVE' | 'DEGRADED' | 'DELETING' | 'DELETED'

/** One uploaded build of a static site. Builds are never changed, so any of them can be served again. */
export interface SiteRevision {
  number: number
  files: number
  bytes: number
  createdBy: string
  createdAt: string
  live: boolean
  desired: boolean
}

/** A frontend served by CloudFront from S3, with /api/* going to one of the application's services. */
export interface Site {
  id: string
  applicationId: string
  name: string
  status: SiteStatus
  ready: boolean
  /** https://<id>.cloudfront.net, once the distribution exists. */
  url: string | null
  /** The service /api/* goes to, if any. */
  api: string | null
  liveRevision: number | null
  desiredRevision: number | null
  message: string | null
  revisions: SiteRevision[]
  createdAt: string
  updatedAt: string
}

export interface Component {
  kind: 'service' | 'addon' | 'site'
  id: string
  name: string
  type: string
  status: string
  ready: boolean
  message: string | null
  url: string | null
  needs: NeedView[] | null
  /** For a site, the service its /api/* goes to. */
  api: string | null
}

export interface Application {
  id: string
  name: string
  status: 'ACTIVE' | 'DELETING' | 'DELETED'
  state: ApplicationState
  conditions: Condition[]
  components: Component[]
  /** Where the data of each deleted database is: kept after the database is gone. */
  finalSnapshots: { addon: string; snapshot: string; taken: boolean }[]
  createdAt: string
  updatedAt: string
}

export type DeployInput = Partial<Omit<CreateServiceInput, 'name'>> & { revisionId?: string }
