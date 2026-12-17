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
