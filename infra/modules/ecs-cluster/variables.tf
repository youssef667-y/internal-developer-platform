variable "name" {
  type = string
}

variable "tags" {
  type = map(string)
}

variable "log_retention_days" {
  type        = number
  description = "Days to keep tenant container logs."
  default     = 7
}
