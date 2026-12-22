variable "name" {
  description = "Name prefix, such as mini-paas-dev."
  type        = string
}

variable "tags" {
  description = "Tags for every resource."
  type        = map(string)
  default     = {}
}
