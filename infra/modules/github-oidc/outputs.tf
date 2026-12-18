output "role_arn" {
  description = "Set as the AWS_CI_ROLE_ARN repository variable in GitHub."
  value       = aws_iam_role.ci.arn
}

output "deploy_role_arn" {
  description = "Role for the CD workflow (repository variable AWS_DEPLOY_ROLE_ARN), when deploy is set."
  value       = one(aws_iam_role.deploy[*].arn)
}
