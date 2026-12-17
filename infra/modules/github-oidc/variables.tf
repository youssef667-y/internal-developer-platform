variable "name" {
  type = string
}

variable "github_repository" {
  type        = string
  description = "Repository allowed to assume the CI role, as owner/name."

  validation {
    condition     = can(regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$", var.github_repository))
    error_message = "Use the form owner/name."
  }
}

variable "state_bucket_name" {
  type        = string
  description = "S3 bucket holding the Terraform state, or empty while state is local."
  default     = ""
}

variable "tags" {
  type    = map(string)
  default = {}
}
