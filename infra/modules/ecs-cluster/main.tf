resource "aws_ecs_cluster" "this" {
  name = var.name

  tags = var.tags
}

# Shared log group for tenant containers. Each service writes to its own stream prefix
# (paas-{tenant}-{service}), so one group serves the whole cluster.
resource "aws_cloudwatch_log_group" "services" {
  name              = "/${var.name}/services"
  retention_in_days = var.log_retention_days

  tags = var.tags
}
