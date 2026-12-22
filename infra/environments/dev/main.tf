locals {
  common_tags = {
    project     = var.project_name
    environment = var.environment
    managed-by  = "terraform"
  }

  name = "${var.project_name}-${var.environment}"

  # The control plane runs on AWS once an image tag is set (Phase 2). Until then it runs on a
  # laptop (Phase 1), and none of the resources below that cost money exist.
  aws_control_plane = var.control_plane_image_tag != null && var.control_plane_image_tag != ""
  # The UI on ECS behind CloudFront (ADR 0023), unless CloudFront is turned off (new AWS accounts
  # need to be verified by AWS Support before they can create CloudFront distributions).
  aws_frontend = local.aws_control_plane && var.cloudfront_enabled
  ui_image_tag = coalesce(var.ui_image_tag, var.control_plane_image_tag, "none")

  # Sign-in redirect URLs, matched exactly by Cognito: the UI sends its origin with a trailing slash.
  ui_urls = concat(var.ui_urls, local.aws_frontend ? ["${module.frontend[0].url}/"] : [])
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
  cluster_name                         = module.ecs_cluster.cluster_name
  listener_arn                         = module.alb.listener_arn
  vpc_id                               = module.network.vpc_id
  addons_db_subnet_group_name          = module.network.addons_db_subnet_group_name
  sites_bucket_arn                     = local.aws_frontend ? module.sites[0].bucket_arn : null
  protected_distribution_arns          = local.aws_frontend ? [module.frontend[0].distribution_arn] : []
  tags                                 = local.common_tags
}

# Static sites of tenant applications (Phase 3 item 3, ADR 0024): served by CloudFront, like the
# platform's front door, so they come and go with it.
module "sites" {
  source = "../../modules/sites"
  count  = local.aws_frontend ? 1 : 0

  name = local.name
  tags = local.common_tags
}

module "cognito" {
  source = "../../modules/cognito"

  name                    = "${var.project_name}-${var.environment}"
  callback_urls           = local.ui_urls
  logout_urls             = local.ui_urls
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

  deploy = local.aws_control_plane ? {
    ecr_repository_arn    = module.control_plane_registry.repository_arn
    ecs_service_arn       = module.control_plane[0].service_arn
    task_role_arns        = [module.iam.control_plane_role_arn, module.control_plane[0].execution_role_arn]
    ui_ecr_repository_arn = local.aws_frontend ? module.ui_registry.repository_arn : null
    ui_ecs_service_arn    = one(module.ui[*].service_arn)
    ui_task_role_arns     = module.ui[*].execution_role_arn
  } : null
}

# --- Control plane on AWS (Phase 2) ---------------------------------------------------------------

# Exists from the start, empty and free, so the first image can be pushed before the service
# that runs it is created (see infra/README.md).
module "control_plane_registry" {
  source = "../../modules/ecr"

  name = "${local.name}-control-plane"
  tags = local.common_tags
}

# The platform UI's image (ui/Dockerfile), also there from the start and free while empty.
module "ui_registry" {
  source = "../../modules/ecr"

  name = "${local.name}-ui"
  tags = local.common_tags
}

# Optional: builds images inside AWS for machines with a slow uplink (infra/README.md).
module "image_builder" {
  source = "../../modules/image-builder"
  count  = var.image_builder_enabled ? 1 : 0

  name            = local.name
  repository_arns = [module.control_plane_registry.repository_arn, module.ui_registry.repository_arn, module.ecr.repository_arn]
  tags            = local.common_tags
}

module "database" {
  source = "../../modules/rds"
  count  = local.aws_control_plane ? 1 : 0

  name                   = local.name
  vpc_id                 = module.network.vpc_id
  subnet_ids             = module.network.public_subnet_ids
  client_security_groups = { control-plane = module.control_plane[0].security_group_id }
  deletion_protection    = var.database_deletion_protection
  backup_retention_days  = var.database_backup_retention_days
  tags                   = local.common_tags
}

# CloudFront sends this value to the ALB, and only requests carrying it reach the control plane.
# Generated once by Secrets Manager and then kept: terraform_data ignores later values.
data "aws_secretsmanager_random_password" "origin_header" {
  count = local.aws_control_plane ? 1 : 0

  password_length     = 48
  exclude_punctuation = true
}

resource "terraform_data" "origin_header" {
  count = local.aws_control_plane ? 1 : 0

  input = data.aws_secretsmanager_random_password.origin_header[0].random_password

  lifecycle {
    ignore_changes = [input]
  }
}

module "control_plane" {
  source = "../../modules/control-plane"
  count  = local.aws_control_plane ? 1 : 0

  name                  = local.name
  vpc_id                = module.network.vpc_id
  subnet_ids            = module.network.public_subnet_ids
  cluster_arn           = module.ecs_cluster.cluster_arn
  alb_security_group_id = module.network.alb_security_group_id
  listener_arn          = module.alb.listener_arn
  image                 = "${module.control_plane_registry.repository_url}:${var.control_plane_image_tag}"
  task_role_arn         = module.iam.control_plane_role_arn
  origin_header_value   = terraform_data.origin_header[0].output

  database = {
    address    = module.database[0].address
    port       = module.database[0].port
    name       = module.database[0].database_name
    secret_arn = module.database[0].master_user_secret_arn
  }
  secret_arns = [module.database[0].master_user_secret_arn]

  cognito_issuer    = module.cognito.issuer
  cognito_client_id = module.cognito.ui_client_id

  # The same settings a laptop control plane uses (warmup/README.md), for tenant services.
  environment = merge({
    PROVIDER_TYPE                      = "ecs"
    PROVIDER_ECS_REGION                = var.aws_region
    PROVIDER_ECS_CLUSTER               = module.ecs_cluster.cluster_name
    PROVIDER_ECS_SUBNETS               = join(",", module.network.public_subnet_ids)
    PROVIDER_ECS_SECURITY_GROUPS       = module.network.task_security_group_id
    PROVIDER_ECS_EXECUTION_ROLE_ARN    = module.iam.execution_role_arn
    PROVIDER_ECS_LOG_GROUP             = module.ecs_cluster.services_log_group_name
    PROVIDER_ECS_VPC_ID                = module.network.vpc_id
    PROVIDER_ECS_LISTENER_ARN          = module.alb.listener_arn
    PROVIDER_RDS_SUBNET_GROUP          = module.network.addons_db_subnet_group_name
    PROVIDER_RDS_BACKUP_RETENTION_DAYS = tostring(var.database_backup_retention_days)
    AUTH_ALLOWED_ORIGINS               = local.aws_frontend ? module.frontend[0].url : join(",", [for url in var.ui_urls : trimsuffix(url, "/")])
    RECONCILER_SCHEDULING_ENABLED      = "true"
    PLATFORM_IMAGES_ALLOWED            = join(",", concat([module.ecr.repository_url], var.allowed_images))
    }, local.aws_frontend ? {
    PROVIDER_SITES_BUCKET                   = module.sites[0].bucket_name
    PROVIDER_SITES_ORIGIN_ACCESS_CONTROL_ID = module.sites[0].origin_access_control_id
    PROVIDER_SITES_SPA_FUNCTION_ARN         = module.sites[0].spa_function_arn
    PROVIDER_SITES_API_FUNCTION_ARN         = module.sites[0].api_function_arn
    PROVIDER_SITES_ALB_DNS_NAME             = module.alb.alb_dns_name
    } : {}, var.base_domain == "" ? {} : {
    PROVIDER_ECS_BASE_DOMAIN = var.base_domain
  })

  tags = local.common_tags
}

# The UI service gets its own header value so that the ALB can tell UI and API requests apart.
# Both values only travel between CloudFront and the ALB.
module "frontend" {
  source = "../../modules/frontend"
  count  = local.aws_frontend ? 1 : 0

  name                   = local.name
  alb_dns_name           = module.alb.alb_dns_name
  origin_header_value    = terraform_data.origin_header[0].output
  ui_origin_header_value = "${terraform_data.origin_header[0].output}-ui"
  tags                   = local.common_tags
}

module "ui" {
  source = "../../modules/ui"
  count  = local.aws_frontend ? 1 : 0

  name                  = local.name
  vpc_id                = module.network.vpc_id
  subnet_ids            = module.network.public_subnet_ids
  cluster_arn           = module.ecs_cluster.cluster_arn
  alb_security_group_id = module.network.alb_security_group_id
  listener_arn          = module.alb.listener_arn
  image                 = "${module.ui_registry.repository_url}:${local.ui_image_tag}"
  origin_header_value   = "${terraform_data.origin_header[0].output}-ui"
  cognito_domain        = module.cognito.hosted_ui_url
  cognito_client_id     = module.cognito.ui_client_id
  grafana_url           = var.grafana_url
  tags                  = local.common_tags
}
