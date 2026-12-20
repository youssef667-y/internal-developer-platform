resource "aws_vpc" "this" {
  #checkov:skip=CKV2_AWS_11:Flow logs cost money per GB; enable them with the Phase 2 observability work.
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = merge(var.tags, {
    Name = "${var.name}-vpc"
  })
}

# Nothing uses the VPC's default security group; make sure it allows no traffic at all.
resource "aws_default_security_group" "this" {
  vpc_id = aws_vpc.this.id

  tags = merge(var.tags, {
    Name = "${var.name}-default-deny"
  })
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id

  tags = merge(var.tags, {
    Name = "${var.name}-igw"
  })
}

resource "aws_subnet" "public" {
  #checkov:skip=CKV_AWS_130:Public subnets without NAT by design (ADR 0006); tasks need a public IP to pull images.
  count = length(var.availability_zones)

  vpc_id                  = aws_vpc.this.id
  cidr_block              = cidrsubnet(var.vpc_cidr, 4, count.index)
  availability_zone       = var.availability_zones[count.index]
  map_public_ip_on_launch = true

  tags = merge(var.tags, {
    Name = "${var.name}-public-${count.index + 1}"
    Tier = "public"
  })
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.this.id

  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.this.id
  }

  tags = merge(var.tags, {
    Name = "${var.name}-public-routes"
  })
}

resource "aws_route_table_association" "public" {
  count = length(aws_subnet.public)

  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

resource "aws_security_group" "alb" {
  #checkov:skip=CKV_AWS_260:The shared ALB is the platform's public HTTP entry point.
  #checkov:skip=CKV2_AWS_5:Attached to the ALB in the alb module.
  name        = "${var.name}-alb"
  description = "Public HTTP access to the shared Mini-PaaS ALB"
  vpc_id      = aws_vpc.this.id

  ingress {
    description = "HTTP from the internet"
    from_port   = 80
    to_port     = 80
    protocol    = "tcp"
    cidr_blocks = ["0.0.0.0/0"]
  }

  egress {
    description = "ALB to targets inside the VPC only"
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = [var.vpc_cidr]
  }

  tags = merge(var.tags, {
    Name = "${var.name}-alb"
  })
}

resource "aws_security_group" "tasks" {
  #checkov:skip=CKV_AWS_382:Without NAT or VPC endpoints (ADR 0006) tasks reach registries and AWS APIs over the internet.
  #checkov:skip=CKV2_AWS_5:Attached to tenant ECS services by the control plane at runtime.
  name        = "${var.name}-tasks"
  description = "Ingress to tenant tasks only from the shared ALB"
  vpc_id      = aws_vpc.this.id

  ingress {
    description     = "Tenant service traffic from the ALB"
    from_port       = 0
    to_port         = 65535
    protocol        = "tcp"
    security_groups = [aws_security_group.alb.id]
  }

  egress {
    description = "Allow tasks to reach image registries and dependencies"
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }

  tags = merge(var.tags, {
    Name = "${var.name}-tasks"
  })
}

# Where the PostgreSQL add-ons of tenant applications are created (Phase 3, ADR 0021). Free; the
# instances are created by the control plane, never publicly accessible, and reachable only from
# the services that need them (each add-on gets its own security groups).
resource "aws_db_subnet_group" "addons" {
  name        = "${var.name}-addons"
  description = "Tenant database add-ons"
  subnet_ids  = aws_subnet.public[*].id
  tags        = var.tags
}
