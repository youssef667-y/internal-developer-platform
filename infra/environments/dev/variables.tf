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
