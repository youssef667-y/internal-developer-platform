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

variable "origin_header_name" {
  type    = string
  default = "X-Mini-Paas-Origin"
}

variable "origin_header_value" {
  type        = string
  sensitive   = true
  description = "CloudFront sends it with every UI request; the listener rule forwards on it alone."
}

variable "cognito_domain" {
  type        = string
  description = "The hosted UI's base URL, written into /config.json."
}

variable "cognito_client_id" {
  type = string
}

variable "grafana_url" {
  type        = string
  default     = null
  description = "Grafana's base URL for the Metrics buttons; null hides them."
}

variable "cpu" {
  type    = number
  default = 256
}

variable "memory" {
  type    = number
  default = 512
}

variable "desired_count" {
  type    = number
  default = 1
}

variable "log_retention_days" {
  type    = number
  default = 7
}
