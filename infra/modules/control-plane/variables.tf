variable "name" {
  type = string
}

variable "tags" {
  type = map(string)
}

variable "vpc_id" {
  type = string
}

variable "subnet_ids" {
  type = list(string)
}

variable "cluster_arn" {
  type = string
}

variable "alb_security_group_id" {
  type = string
}

variable "listener_arn" {
  type = string
}

variable "image" {
  type        = string
  description = "Initial image; CD deploys later ones by registering new task definition revisions."
}

variable "task_role_arn" {
  type        = string
  description = "The control-plane role (iam module)."
}

variable "cpu" {
  type    = number
  default = 512
}

variable "memory" {
  type    = number
  default = 1024
}

variable "desired_count" {
  type    = number
  default = 1
}

variable "database" {
  type = object({
    address    = string
    port       = number
    name       = string
    secret_arn = string
  })
  description = "Connection details; secret_arn holds username and password (RDS-managed)."
}

variable "secret_arns" {
  type        = list(string)
  description = "Secrets the task reads at startup (at least the database secret)."
}

variable "cognito_issuer" {
  type = string
}

variable "cognito_client_id" {
  type = string
}

variable "origin_header_name" {
  type    = string
  default = "X-Mini-Paas-Origin"
}

variable "origin_header_value" {
  type        = string
  description = "Secret CloudFront sends to the ALB; requests without it never reach the control plane."
  sensitive   = true
}

variable "environment" {
  type        = map(string)
  description = "More environment variables, e.g. the PROVIDER_ECS_* settings for tenant services."
  default     = {}
}

variable "monitoring_security_groups" {
  type        = map(string)
  description = "Security groups allowed to scrape the management port, by a name known before apply."
  default     = {}
}

variable "log_retention_days" {
  type    = number
  default = 7
}
