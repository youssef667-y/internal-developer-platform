# The control plane on ECS Fargate (Phase 2). It sits behind the platform's ALB, but only requests
# that come through CloudFront reach it: CloudFront adds a secret header, and the listener rule
# forwards on that header alone. The management port (actuator: health, Prometheus) is reachable
# from the ALB for health checks and from the monitoring security group, never through a listener.
#
# The task runs with the control-plane IAM role from the iam module, the same least-privilege role
# a laptop control plane assumes. CD replaces the image by registering new task definition
# revisions, so Terraform ignores the service's task definition after creation.

data "aws_region" "current" {}

locals {
  api_port        = 8080
  management_port = 9090
  container_name  = "control-plane"
}

resource "aws_cloudwatch_log_group" "this" {
  #checkov:skip=CKV_AWS_158:Encrypted by CloudWatch Logs by default; a customer managed KMS key adds cost.
  #checkov:skip=CKV_AWS_338:Short retention on purpose to keep cost down.
  name              = "/${var.name}/control-plane"
  retention_in_days = var.log_retention_days
  tags              = var.tags
}

# --- Execution role: pull the image, write logs, read the database secret at startup -------------

data "aws_iam_policy_document" "ecs_tasks_assume" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "execution" {
  name               = "${var.name}-control-plane-execution"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume.json
  tags               = var.tags
}

resource "aws_iam_role_policy_attachment" "execution" {
  role       = aws_iam_role.execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

data "aws_iam_policy_document" "execution_secrets" {
  statement {
    sid       = "ReadControlPlaneSecrets"
    effect    = "Allow"
    actions   = ["secretsmanager:GetSecretValue"]
    resources = var.secret_arns
  }
}

resource "aws_iam_role_policy" "execution_secrets" {
  name   = "read-control-plane-secrets"
  role   = aws_iam_role.execution.id
  policy = data.aws_iam_policy_document.execution_secrets.json
}

# --- Network -----------------------------------------------------------------------------------

resource "aws_security_group" "this" {
  name        = "${var.name}-control-plane"
  description = "Control plane tasks: API from the ALB, management port from the ALB and monitoring"
  vpc_id      = var.vpc_id
  tags        = merge(var.tags, { Name = "${var.name}-control-plane" })
}

resource "aws_vpc_security_group_ingress_rule" "api_from_alb" {
  security_group_id            = aws_security_group.this.id
  description                  = "API from the load balancer"
  referenced_security_group_id = var.alb_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = local.api_port
  to_port                      = local.api_port
}

resource "aws_vpc_security_group_ingress_rule" "health_from_alb" {
  security_group_id            = aws_security_group.this.id
  description                  = "Health checks from the load balancer"
  referenced_security_group_id = var.alb_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = local.management_port
  to_port                      = local.management_port
}

resource "aws_vpc_security_group_ingress_rule" "metrics_from_monitoring" {
  for_each = var.monitoring_security_groups

  security_group_id            = aws_security_group.this.id
  description                  = "Prometheus (${each.key}) scrapes the management port"
  referenced_security_group_id = each.value
  ip_protocol                  = "tcp"
  from_port                    = local.management_port
  to_port                      = local.management_port
}

# AWS APIs, ECR and the database. Without NAT (ADR 0006) the AWS endpoints are reached over the
# internet gateway, so egress cannot be narrowed to the VPC.
resource "aws_vpc_security_group_egress_rule" "all" {
  security_group_id = aws_security_group.this.id
  description       = "AWS APIs, image registry and PostgreSQL"
  ip_protocol       = "-1"
  cidr_ipv4         = "0.0.0.0/0"
}

resource "aws_lb_target_group" "this" {
  #checkov:skip=CKV_AWS_378:HTTP between the ALB and the tasks inside the VPC; TLS ends at CloudFront (see the threat model).
  name                 = substr("${var.name}-cp", 0, 32)
  port                 = local.api_port
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = var.vpc_id
  deregistration_delay = 30

  health_check {
    path                = "/actuator/health"
    port                = tostring(local.management_port)
    matcher             = "200"
    interval            = 15
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }

  tags = var.tags
}

# High priority number: the control plane gives tenant services the lowest free priorities, so
# this rule never competes with them. It only matches requests carrying CloudFront's secret.
resource "aws_lb_listener_rule" "api" {
  listener_arn = var.listener_arn
  priority     = 49000

  condition {
    http_header {
      http_header_name = var.origin_header_name
      values           = [var.origin_header_value]
    }
  }

  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.this.arn
  }

  tags = var.tags
}

# --- Task and service ---------------------------------------------------------------------------

resource "aws_ecs_task_definition" "this" {
  family                   = "${var.name}-control-plane"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.cpu
  memory                   = var.memory
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = var.task_role_arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  # Tomcat needs a writable temporary directory; everything else is read-only.
  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([{
    name                   = local.container_name
    image                  = var.image
    essential              = true
    readonlyRootFilesystem = true
    portMappings = [
      { containerPort = local.api_port, protocol = "tcp" },
      { containerPort = local.management_port, protocol = "tcp" },
    ]
    mountPoints = [{ sourceVolume = "tmp", containerPath = "/tmp", readOnly = false }]
    environment = [for key in sort(keys(local.environment)) : { name = key, value = local.environment[key] }]
    secrets = [
      { name = "DB_USERNAME", valueFrom = "${var.database.secret_arn}:username::" },
      { name = "DB_PASSWORD", valueFrom = "${var.database.secret_arn}:password::" },
    ]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.this.name
        awslogs-region        = data.aws_region.current.name
        awslogs-stream-prefix = "control-plane"
      }
    }
  }])

  tags = var.tags
}

locals {
  environment = merge({
    DB_URL                 = "jdbc:postgresql://${var.database.address}:${var.database.port}/${var.database.name}?sslmode=require"
    MANAGEMENT_SERVER_PORT = tostring(local.management_port)
    HEALTH_SHOW_DETAILS    = "never"
    AUTH_MODE              = "cognito"
    AUTH_COGNITO_ISSUER    = var.cognito_issuer
    AUTH_COGNITO_CLIENT_ID = var.cognito_client_id
  }, var.environment)
}

resource "aws_ecs_service" "this" {
  #checkov:skip=CKV_AWS_333:No NAT gateway (ADR 0006): the public IP reaches ECR and AWS APIs; the security group admits only the ALB.
  name                               = "${var.name}-control-plane"
  cluster                            = var.cluster_arn
  task_definition                    = aws_ecs_task_definition.this.arn
  desired_count                      = var.desired_count
  launch_type                        = "FARGATE"
  health_check_grace_period_seconds  = 180
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  propagate_tags                     = "SERVICE"
  enable_execute_command             = false

  network_configuration {
    subnets          = var.subnet_ids
    security_groups  = [aws_security_group.this.id]
    assign_public_ip = true # No NAT (ADR 0006): the public IP reaches ECR and the AWS APIs.
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.this.arn
    container_name   = local.container_name
    container_port   = local.api_port
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  lifecycle {
    ignore_changes = [task_definition]
  }

  tags       = var.tags
  depends_on = [aws_lb_listener_rule.api]
}
