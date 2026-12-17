variable "name" {
  type = string
}

variable "tags" {
  type = map(string)
}

variable "callback_urls" {
  type        = list(string)
  description = "Where the hosted UI may send users back to after sign-in (the React UI)."
}

variable "logout_urls" {
  type        = list(string)
  description = "Where the hosted UI may send users back to after sign-out."
}

variable "tenants" {
  type        = list(string)
  description = "Tenant (team) names; each gets a tenant-<name> group."
  default     = ["dev"]

  validation {
    condition     = alltrue([for tenant in var.tenants : can(regex("^[a-z0-9]([a-z0-9-]{0,48}[a-z0-9])?$", tenant))])
    error_message = "Tenant names use lowercase letters, digits and hyphens, at most 50 characters."
  }
}

variable "allow_cli_password_auth" {
  type        = bool
  description = "Allow USER_PASSWORD_AUTH, so that a token can be fetched with the AWS CLI for scripts and demos."
  default     = false
}

variable "deletion_protection" {
  type        = bool
  description = "Protect the user pool from deletion. Off in the sandbox, which is destroyed after each session."
  default     = false
}
