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
