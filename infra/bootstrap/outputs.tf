output "state_bucket_name" {
  description = "Put this in infra/environments/dev/backend.hcl (see backend.hcl.example)."
  value       = aws_s3_bucket.state.bucket
}
