output "user_pool_id" {
  value = aws_cognito_user_pool.this.id
}

output "ui_client_id" {
  value = aws_cognito_user_pool_client.ui.id
}

output "issuer" {
  description = "Issuer of the pool's tokens (auth.cognito.issuer of the control plane)."
  value       = "https://cognito-idp.${data.aws_region.current.name}.amazonaws.com/${aws_cognito_user_pool.this.id}"
}

output "hosted_ui_url" {
  value = "https://${aws_cognito_user_pool_domain.this.domain}.auth.${data.aws_region.current.name}.amazoncognito.com"
}
