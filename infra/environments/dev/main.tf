locals {
  common_tags = {
    project     = var.project_name
    environment = var.environment
    managed-by  = "terraform"
  }
}

module "network" {
  source = "../../modules/network"

  name               = "${var.project_name}-${var.environment}"
  vpc_cidr           = var.vpc_cidr
  availability_zones = var.availability_zones
  tags               = local.common_tags
}

module "ecs_cluster" {
  source = "../../modules/ecs-cluster"

  name               = "${var.project_name}-${var.environment}"
  log_retention_days = 7
  tags               = local.common_tags
}

module "alb" {
  source = "../../modules/alb"

  name              = "${var.project_name}-${var.environment}"
  subnet_ids        = module.network.public_subnet_ids
  security_group_id = module.network.alb_security_group_id
  tags              = local.common_tags
}

module "ecr" {
  source = "../../modules/ecr"

  name = "${var.project_name}-${var.environment}-tenant-services"
  tags = local.common_tags
}

module "iam" {
  source = "../../modules/iam"

  name                                 = "${var.project_name}-${var.environment}"
  control_plane_trusted_principal_arns = var.control_plane_trusted_principal_arns
  services_log_group_arn               = module.ecs_cluster.services_log_group_arn
  tags                                 = local.common_tags
}

module "cognito" {
  source = "../../modules/cognito"

  name                    = "${var.project_name}-${var.environment}"
  callback_urls           = var.ui_urls
  logout_urls             = var.ui_urls
  tenants                 = var.tenants
  allow_cli_password_auth = var.allow_cli_password_auth
  tags                    = local.common_tags
}

module "budget" {
  source = "../../modules/budget"

  name               = "${var.project_name}-${var.environment}"
  limit_usd          = var.monthly_budget_usd
  notification_email = var.budget_notification_email
  tags               = local.common_tags
}

# Off until a GitHub repository is configured (github_repository in terraform.tfvars).
module "github_oidc" {
  source = "../../modules/github-oidc"
  count  = var.github_repository == "" ? 0 : 1

  name              = "${var.project_name}-${var.environment}"
  github_repository = var.github_repository
  state_bucket_name = var.state_bucket_name
  tags              = local.common_tags
}
