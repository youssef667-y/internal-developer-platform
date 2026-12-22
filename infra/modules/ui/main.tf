# The platform's own UI as a container on ECS Fargate (ADR 0023): nginx serving the React build
# (ui/Dockerfile), behind the same ALB as the control plane. CloudFront stays in front: without a
# custom domain the ALB cannot serve HTTPS, and Cognito only redirects to HTTPS URLs. CloudFront
# reaches this service with its own secret header value, different from the API's, so the ALB
# can tell the two apart: /api/* goes to the control plane, everything else comes here.
#
# Like the control plane, CD deploys new images by registering task definition revisions, so
# Terraform ignores the service's task definition after creation.

data "aws_region" "current" {}

locals {
  port           = 8080
  container_name = "ui"
}

resource "aws_cloudwatch_log_group" "this" {
  #checkov:skip=CKV_AWS_158:Encrypted by CloudWatch Logs by default; a customer managed KMS key adds cost.
  #checkov:skip=CKV_AWS_338:Short retention on purpose to keep cost down.
  name              = "/${var.name}/ui"
  retention_in_days = var.log_retention_days
  tags              = var.tags
}

# --- Execution role: pull the image and write logs. The task itself calls nothing -----------------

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
  name               = "${var.name}-ui-execution"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume.json
  tags               = var.tags
}

resource "aws_iam_role_policy_attachment" "execution" {
  role       = aws_iam_role.execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

# --- Network -----------------------------------------------------------------------------------

resource "aws_security_group" "this" {
  name        = "${var.name}-ui"
  description = "Platform UI tasks: HTTP from the ALB only"
  vpc_id      = var.vpc_id
  tags        = merge(var.tags, { Name = "${var.name}-ui" })
}

resource "aws_vpc_security_group_ingress_rule" "http_from_alb" {
  security_group_id            = aws_security_group.this.id
  description                  = "HTTP and health checks from the load balancer"
  referenced_security_group_id = var.alb_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = local.port
  to_port                      = local.port
}

# The image registry. Without NAT (ADR 0006) it is reached over the internet gateway.
resource "aws_vpc_security_group_egress_rule" "https" {
  security_group_id = aws_security_group.this.id
  description       = "Image registry over HTTPS"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = "0.0.0.0/0"
}

resource "aws_lb_target_group" "this" {
  #checkov:skip=CKV_AWS_378:HTTP between the ALB and the tasks inside the VPC; TLS ends at CloudFront (see the threat model).
  name                 = substr("${var.name}-ui", 0, 32)
  port                 = local.port
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = var.vpc_id
  deregistration_delay = 15

  health_check {
    path                = "/healthz"
    matcher             = "200"
    interval            = 15
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }

  tags = var.tags
}

# Next to the API's rule (49000), far above the priorities the control plane gives tenant
# services. It only matches requests carrying CloudFront's UI secret.
resource "aws_lb_listener_rule" "ui" {
  listener_arn = var.listener_arn
  priority     = 49001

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
  family                   = "${var.name}-ui"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.cpu
  memory                   = var.memory
  execution_role_arn       = aws_iam_role.execution.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  # nginx writes its pid and temporary files to /tmp, and renders its configuration into conf.d
  # at startup; everything else is read-only.
  volume {
    name = "tmp"
  }

  volume {
    name = "nginx-conf"
  }

  container_definitions = jsonencode([{
    name                   = local.container_name
    image                  = var.image
    essential              = true
    readonlyRootFilesystem = true
    portMappings           = [{ containerPort = local.port, protocol = "tcp" }]
    mountPoints = [
      { sourceVolume = "tmp", containerPath = "/tmp", readOnly = false },
      { sourceVolume = "nginx-conf", containerPath = "/etc/nginx/conf.d", readOnly = false },
    ]
    environment = [
      { name = "COGNITO_DOMAIN", value = var.cognito_domain },
      { name = "COGNITO_CLIENT_ID", value = var.cognito_client_id },
      { name = "GRAFANA_URL", value = var.grafana_url == null ? "" : var.grafana_url },
    ]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.this.name
        awslogs-region        = data.aws_region.current.name
        awslogs-stream-prefix = "ui"
      }
    }
  }])

  tags = var.tags
}

resource "aws_ecs_service" "this" {
  #checkov:skip=CKV_AWS_333:No NAT gateway (ADR 0006): the public IP reaches ECR; the security group admits only the ALB.
  name                               = "${var.name}-ui"
  cluster                            = var.cluster_arn
  task_definition                    = aws_ecs_task_definition.this.arn
  desired_count                      = var.desired_count
  launch_type                        = "FARGATE"
  health_check_grace_period_seconds  = 30
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  propagate_tags                     = "SERVICE"
  enable_execute_command             = false

  network_configuration {
    subnets          = var.subnet_ids
    security_groups  = [aws_security_group.this.id]
    assign_public_ip = true # No NAT (ADR 0006): the public IP reaches ECR.
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.this.arn
    container_name   = local.container_name
    container_port   = local.port
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  lifecycle {
    ignore_changes = [task_definition]
  }

  tags       = var.tags
  depends_on = [aws_lb_listener_rule.ui]
}
