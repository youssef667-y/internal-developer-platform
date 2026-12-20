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
  type        = list(string)
  description = "At least two subnets in different availability zones."
}

variable "client_security_groups" {
  type        = map(string)
  description = "Security groups allowed to connect on 5432, by a name known before apply, e.g. { control-plane = sg-... }."
}

variable "instance_class" {
  type    = string
  default = "db.t4g.micro"
}

variable "database_name" {
  type    = string
  default = "mini_paas"
}

variable "username" {
  type    = string
  default = "mini_paas"
}

variable "deletion_protection" {
  type        = bool
  description = "Refuse to delete the database. Set to false, apply, then destroy: a final snapshot is always taken."
  default     = true
}

variable "backup_retention_days" {
  type        = number
  description = "Automated backups kept, in days. Accounts on the AWS free plan allow at most 1."
  default     = 7
}

variable "log_retention_days" {
  type        = number
  default     = 7
  description = "How long the database's exported PostgreSQL logs are kept."
}
