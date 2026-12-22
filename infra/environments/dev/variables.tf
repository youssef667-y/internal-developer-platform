variable "aws_region" {
  type        = string
  description = "AWS region for the sandbox environment."
}

variable "project_name" {
  type        = string
  description = "Lowercase project name used in AWS resource names."
  default     = "mini-paas"
}

variable "environment" {
  type    = string
  default = "dev"
}

variable "vpc_cidr" {
  type    = string
  default = "10.42.0.0/16"
}

variable "availability_zones" {
  type        = list(string)
  description = "Two availability zones in aws_region."
}

variable "monthly_budget_usd" {
  type    = number
  default = 10
}

variable "budget_notification_email" {
  type        = string
  description = "Email address for AWS Budget notifications."
  sensitive   = true
}

variable "control_plane_trusted_principal_arns" {
  type        = list(string)
  description = "IAM principals allowed to assume the control-plane role from a laptop."
  default     = []
}

variable "github_repository" {
  type        = string
  description = "GitHub repository (owner/name) whose Actions may assume the read-only CI role. Empty: no CI role."
  default     = ""
}

variable "state_bucket_name" {
  type        = string
  description = "S3 bucket of the remote state (see infra/bootstrap), so the CI role can read it. Empty while state is local."
  default     = ""
}

variable "ui_urls" {
  type        = list(string)
  description = "Origins of the React UI, used as Cognito callback and sign-out URLs."
  default     = ["http://localhost:5173/"]
}

variable "tenants" {
  type        = list(string)
  description = "Tenant (team) names; each gets a Cognito group tenant-<name>."
  default     = ["dev"]
}

variable "allow_cli_password_auth" {
  type        = bool
  description = "Allow fetching a token from a terminal with USER_PASSWORD_AUTH (demos and scripts)."
  default     = true
}

# --- Control plane on AWS (Phase 2) ---------------------------------------------------------------

variable "control_plane_image_tag" {
  type        = string
  description = <<-EOT
    Tag of a control plane image already pushed to the control-plane ECR repository. Setting it
    creates the database, the control plane service and the CloudFront distribution for the UI
    (about $35 a month, see infra/README.md). Null: the control plane runs on a laptop instead.
    After the first apply, the CD workflow deploys new images; this value only matters again if
    the service is recreated.
  EOT
  default     = null
}

variable "image_builder_enabled" {
  type        = bool
  description = "Create a CodeBuild project that builds images inside AWS, for a slow uplink (scripts/build-in-aws.sh). Free while idle."
  default     = false
}

variable "ui_image_tag" {
  type        = string
  description = "Tag of the platform UI image in the UI ECR repository (ui/Dockerfile). Null: the control plane's tag, as CD builds both from one commit."
  default     = null
}

variable "database_deletion_protection" {
  type        = bool
  description = "Refuse to delete the control plane's database. Set to false and apply before destroying; a final snapshot is always taken."
  default     = true
}

variable "database_backup_retention_days" {
  type        = number
  description = "Automated backups of the control plane's database, in days. Accounts on the AWS free plan allow at most 1."
  default     = 7
}

variable "cloudfront_enabled" {
  type        = bool
  description = <<-EOT
    Put CloudFront in front of the platform: the UI service on ECS and the API under /api, over
    HTTPS (ADR 0023), and let teams deploy static sites (ADR 0024). New AWS accounts must be
    verified by AWS Support before they can create CloudFront distributions; until then set this to
    false. The API is then reachable only with the origin header, and the UI runs elsewhere.
  EOT
  default     = true
}

variable "base_domain" {
  type        = string
  description = "Optional domain whose subdomains route to tenant services (PROVIDER_ECS_BASE_DOMAIN)."
  default     = ""
}

variable "allowed_images" {
  type        = list(string)
  description = "Registries (ending in /) or repositories tenants may deploy from, besides the platform's own ECR repository."
  default     = ["docker.io/library/", "public.ecr.aws/"]
}

variable "grafana_url" {
  type        = string
  description = "Grafana's URL, for the UI's Metrics button. Null hides the button."
  default     = null
}
