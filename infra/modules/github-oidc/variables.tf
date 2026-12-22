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

variable "deploy" {
  type = object({
    ecr_repository_arn    = string
    ecs_service_arn       = string
    task_role_arns        = list(string)
    ui_ecr_repository_arn = optional(string)
    ui_ecs_service_arn    = optional(string)
    ui_task_role_arns     = optional(list(string), [])
  })
  description = "What the gated CD workflow may deploy to; the UI fields are null when the UI is not hosted on AWS. Null: no deploy role."
  default     = null
}
