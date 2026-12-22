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
  type        = string
  sensitive   = true
  description = "Sent with /api/* requests; the control plane's listener rule matches it."
}

variable "ui_origin_header_value" {
  type        = string
  sensitive   = true
  description = "Sent with every other request; the UI service's listener rule matches it."
}
