# The control plane's PostgreSQL (Phase 2). Private: no public address, and only the security
# groups in client_security_group_ids may connect. The master password is created and rotated by
# RDS in Secrets Manager, so it never appears in Terraform state or in the task definition.
#
# Data safety (spec rule 13): deletion protection is on by default, and deleting the instance
# always takes a final snapshot. Destroying it is therefore two explicit steps: apply with
# deletion_protection = false, then destroy.

resource "aws_db_subnet_group" "this" {
  name       = var.name
  subnet_ids = var.subnet_ids
  tags       = var.tags
}

resource "aws_security_group" "db" {
  name        = "${var.name}-db"
  description = "PostgreSQL of the control plane: reachable from the control plane only"
  vpc_id      = var.vpc_id
  tags        = merge(var.tags, { Name = "${var.name}-db" })
}

# Keyed by a static name, so the rules can be planned before the client groups exist.
resource "aws_vpc_security_group_ingress_rule" "clients" {
  for_each = var.client_security_groups

  security_group_id            = aws_security_group.db.id
  description                  = "PostgreSQL from ${each.key}"
  referenced_security_group_id = each.value
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_db_parameter_group" "this" {
  name   = var.name
  family = "postgres16"

  # Clients must use TLS.
  # RDS applies this one at the next reboot (it is already 1 by default on PostgreSQL 16); saying so
  # keeps every plan from showing a change.
  parameter {
    name         = "rds.force_ssl"
    value        = "1"
    apply_method = "pending-reboot"
  }

  # Statements slower than a second end up in the exported PostgreSQL log.
  parameter {
    name  = "log_min_duration_statement"
    value = "1000"
  }

  tags = var.tags
}

resource "aws_db_instance" "this" {
  #checkov:skip=CKV_AWS_157:Single-AZ to keep the sandbox cheap; Multi-AZ doubles the cost (see infra/README.md).
  #checkov:skip=CKV_AWS_118:Enhanced monitoring adds cost; Prometheus watches the control plane's connection pool instead.
  #checkov:skip=CKV_AWS_353:Performance Insights is not available on db.t4g.micro.
  #checkov:skip=CKV_AWS_354:Performance Insights is not enabled.
  #checkov:skip=CKV2_AWS_30:Slow statements are logged through log_min_duration_statement in the parameter group.
  identifier     = var.name
  engine         = "postgres"
  engine_version = "16"
  instance_class = var.instance_class

  allocated_storage     = 20
  max_allocated_storage = 50
  storage_type          = "gp3"
  storage_encrypted     = true

  db_name                     = var.database_name
  username                    = var.username
  manage_master_user_password = true

  # Exported logs go to the group below, which must exist first.
  depends_on = [aws_cloudwatch_log_group.postgresql]

  db_subnet_group_name   = aws_db_subnet_group.this.name
  vpc_security_group_ids = [aws_security_group.db.id]
  parameter_group_name   = aws_db_parameter_group.this.name
  publicly_accessible    = false
  multi_az               = false

  iam_database_authentication_enabled = true
  enabled_cloudwatch_logs_exports     = ["postgresql"]
  auto_minor_version_upgrade          = true
  apply_immediately                   = true

  backup_retention_period = var.backup_retention_days
  copy_tags_to_snapshot   = true
  deletion_protection     = var.deletion_protection
  skip_final_snapshot     = false
  # The name carries the instance's creation time, so the next teardown does not collide with a
  # snapshot kept from an earlier one. ignore_changes keeps it fixed for the instance's lifetime.
  final_snapshot_identifier = "${var.name}-final-${formatdate("YYYYMMDDhhmm", timestamp())}"

  tags = var.tags

  lifecycle {
    ignore_changes = [final_snapshot_identifier]
  }
}

# RDS creates this group itself the first time it exports logs, without a retention, and leaves it
# behind on destroy. Created here, it expires its logs and goes with the environment.
resource "aws_cloudwatch_log_group" "postgresql" {
  #checkov:skip=CKV_AWS_158:Encrypted by CloudWatch Logs by default; a customer managed KMS key adds cost.
  #checkov:skip=CKV_AWS_338:Short retention on purpose to keep cost down.
  name              = "/aws/rds/instance/${var.name}/postgresql"
  retention_in_days = var.log_retention_days
  tags              = var.tags
}
