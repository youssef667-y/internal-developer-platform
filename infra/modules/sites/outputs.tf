output "bucket_name" {
  description = "The bucket holding every site's builds."
  value       = aws_s3_bucket.sites.bucket
}

output "bucket_arn" {
  description = "For the control plane's policy."
  value       = aws_s3_bucket.sites.arn
}

output "origin_access_control_id" {
  description = "How sites' distributions sign their requests to the bucket."
  value       = aws_cloudfront_origin_access_control.sites.id
}

output "spa_function_arn" {
  description = "The SPA routing function, on each site's default behaviour."
  value       = aws_cloudfront_function.spa.arn
}

output "api_function_arn" {
  description = "The /api prefix function, on each site's /api/* behaviour."
  value       = aws_cloudfront_function.strip_api_prefix.arn
}
