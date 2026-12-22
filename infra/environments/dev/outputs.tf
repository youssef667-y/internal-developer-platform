output "vpc_id" {
  value = module.network.vpc_id
}

output "public_subnet_ids" {
  value = module.network.public_subnet_ids
}

output "alb_security_group_id" {
  value = module.network.alb_security_group_id
}

output "task_security_group_id" {
  value = module.network.task_security_group_id
}

output "ecs_cluster_name" {
  value = module.ecs_cluster.cluster_name
}

output "alb_dns_name" {
  value = module.alb.alb_dns_name
}

output "alb_listener_arn" {
  value = module.alb.listener_arn
}

output "ecr_repository_url" {
  value = module.ecr.repository_url
}

output "execution_role_arn" {
  value = module.iam.execution_role_arn
}

output "control_plane_role_arn" {
  value = module.iam.control_plane_role_arn
}

output "budget_name" {
  value = module.budget.budget_name
}

output "services_log_group_name" {
  value = module.ecs_cluster.services_log_group_name
}

output "github_ci_role_arn" {
  description = "Role for GitHub Actions (AWS_CI_ROLE_ARN), when github_repository is set."
  value       = one(module.github_oidc[*].role_arn)
}

output "cognito_user_pool_id" {
  value = module.cognito.user_pool_id
}

output "cognito_ui_client_id" {
  description = "AUTH_COGNITO_CLIENT_ID of the control plane, and the UI's client id."
  value       = module.cognito.ui_client_id
}

output "cognito_issuer" {
  description = "AUTH_COGNITO_ISSUER of the control plane."
  value       = module.cognito.issuer
}

output "cognito_hosted_ui_url" {
  value = module.cognito.hosted_ui_url
}

output "control_plane_ecr_repository_url" {
  value = module.control_plane_registry.repository_url
}

output "ui_url" {
  description = "The UI, and the API under /api, when the control plane runs on AWS."
  value       = one(module.frontend[*].url)
}

output "ui_ecr_repository_url" {
  value = module.ui_registry.repository_url
}

output "ui_service_name" {
  value = one(module.ui[*].service_name)
}

output "ui_task_family" {
  value = one(module.ui[*].task_family)
}

output "cloudfront_distribution_id" {
  value = one(module.frontend[*].distribution_id)
}

output "control_plane_service_name" {
  value = one(module.control_plane[*].service_name)
}

output "control_plane_task_family" {
  value = one(module.control_plane[*].task_family)
}

output "control_plane_log_group_name" {
  value = one(module.control_plane[*].log_group_name)
}

output "github_deploy_role_arn" {
  value = one(module.github_oidc[*].deploy_role_arn)
}

output "api_origin_header" {
  description = "The header the ALB requires on API requests; CloudFront adds it. To call the API without CloudFront: curl -H \"$(terraform output -raw api_origin_header)\" http://<alb>/services"
  value       = local.aws_control_plane ? "X-Mini-Paas-Origin: ${terraform_data.origin_header[0].output}" : null
  sensitive   = true
}

output "image_builder_project" {
  value = one(module.image_builder[*].project_name)
}

output "image_builder_bucket" {
  value = one(module.image_builder[*].source_bucket)
}

output "sites_bucket" {
  description = "Where static sites' builds are stored (ADR 0024)."
  value       = local.aws_frontend ? module.sites[0].bucket_name : null
}
