variable "name" {
  type = string
}

variable "tags" {
  type = map(string)
}

variable "repository_arns" {
  type        = list(string)
  description = "The ECR repositories the builder may push to."
}

variable "log_retention_days" {
  type    = number
  default = 7
}
