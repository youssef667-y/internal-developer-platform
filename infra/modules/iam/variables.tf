variable "name" {
  type = string
}

variable "tags" {
  type = map(string)
}

variable "control_plane_trusted_principal_arns" {
  type        = list(string)
  description = "IAM principals (for example your sandbox user) allowed to assume the control-plane role, so a laptop-run control plane uses the same least-privilege permissions. Empty means only ECS tasks can assume it."
  default     = []
}

variable "services_log_group_arn" {
  type        = string
  description = "Log group the tenant services write to; the control plane reads it for the logs endpoint."
}

variable "cluster_name" {
  type        = string
  description = "ECS cluster of the tenant services; the control plane may only manage paas-* services in it."
}

variable "listener_arn" {
  type        = string
  description = "The platform listener; the control plane may add rules to it and change only the rules it tagged."
}

variable "vpc_id" {
  type        = string
  description = "The platform VPC; add-on security groups are created in it only."
}

variable "addons_db_subnet_group_name" {
  type        = string
  description = "The DB subnet group add-on databases are created in."
}

variable "sites_bucket_arn" {
  description = "The static sites bucket (ADR 0024); null when static sites are off."
  type        = string
  default     = null
}

variable "protected_distribution_arns" {
  description = "CloudFront distributions the control plane may never touch: the platform's own front door."
  type        = list(string)
  default     = []
}
