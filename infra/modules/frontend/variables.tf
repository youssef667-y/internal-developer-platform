variable "name" {
  type = string
}

variable "tags" {
  type = map(string)
}

variable "alb_dns_name" {
  type = string
}

variable "origin_header_name" {
  type    = string
  default = "X-Mini-Paas-Origin"
}

variable "origin_header_value" {
  type      = string
  sensitive = true
}

variable "cognito_domain" {
  type        = string
  description = "Hosted UI base URL."
}

variable "cognito_client_id" {
  type = string
}

variable "grafana_url" {
  type        = string
  description = "Grafana's URL for the UI's Metrics button; null hides it."
  default     = null
}
