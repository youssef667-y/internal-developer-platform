resource "aws_ecs_cluster" "this" {
  #checkov:skip=CKV_AWS_65:Container Insights is billed per metric; the Phase 2 observability work decides on it.
  name = var.name

  tags = var.tags
}

# Shared log group for tenant containers. Each service writes to its own stream prefix
# (paas-{tenant}-{service}), so one group serves the whole cluster.
resource "aws_cloudwatch_log_group" "services" {
  #checkov:skip=CKV_AWS_158:Encrypted by CloudWatch Logs by default; a customer managed KMS key adds cost.
  #checkov:skip=CKV_AWS_338:Short retention (7 days in dev) on purpose to keep cost down.
  name              = "/${var.name}/services"
  retention_in_days = var.log_retention_days

  tags = var.tags
}
