output "project_name" {
  value = aws_codebuild_project.this.name
}

output "source_bucket" {
  value = aws_s3_bucket.source.id
}
