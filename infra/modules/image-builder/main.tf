# Builds container images inside AWS, for machines whose uplink is too slow to push them
# (infra/README.md, "Building images in AWS"). Only the build context (a zip of a few hundred
# kilobytes) is uploaded; CodeBuild pulls the base images and pushes the result to ECR over AWS's
# network. Optional (image_builder_enabled) and free while idle: about $0.005 per build minute.
#
#   scripts/build-in-aws.sh warmup <control-plane repository url> <tag>

data "aws_region" "current" {}

resource "aws_s3_bucket" "source" {
  #checkov:skip=CKV_AWS_18:Access logging adds a second bucket for build inputs kept a day.
  #checkov:skip=CKV_AWS_144:Cross-region replication is not needed for build inputs.
  #checkov:skip=CKV_AWS_145:SSE-S3 encryption; a customer managed KMS key adds cost.
  #checkov:skip=CKV2_AWS_62:No event notifications are needed.
  #checkov:skip=CKV_AWS_21:Build inputs are uploaded once and expire after a day; versions add nothing.
  bucket_prefix = "${var.name}-build-"
  force_destroy = true
  tags          = var.tags
}

resource "aws_s3_bucket_public_access_block" "source" {
  bucket                  = aws_s3_bucket.source.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "source" {
  bucket = aws_s3_bucket.source.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "source" {
  bucket = aws_s3_bucket.source.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "source" {
  bucket = aws_s3_bucket.source.id

  rule {
    id     = "expire-build-inputs"
    status = "Enabled"
    filter {}

    expiration {
      days = 1
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
}

resource "aws_cloudwatch_log_group" "this" {
  #checkov:skip=CKV_AWS_158:Encrypted by CloudWatch Logs by default; a customer managed KMS key adds cost.
  #checkov:skip=CKV_AWS_338:Short retention on purpose to keep cost down.
  name              = "/${var.name}/image-builder"
  retention_in_days = var.log_retention_days
  tags              = var.tags
}

data "aws_iam_policy_document" "assume" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["codebuild.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "this" {
  name               = "${var.name}-image-builder"
  assume_role_policy = data.aws_iam_policy_document.assume.json
  tags               = var.tags
}

data "aws_iam_policy_document" "this" {
  statement {
    sid       = "WriteBuildLogs"
    effect    = "Allow"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.this.arn}:*"]
  }

  statement {
    sid       = "ReadBuildInputs"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:GetObjectVersion"]
    resources = ["${aws_s3_bucket.source.arn}/*"]
  }

  statement {
    sid       = "EcrLogin"
    effect    = "Allow"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"]
  }

  statement {
    sid    = "PushImages"
    effect = "Allow"
    actions = [
      "ecr:BatchCheckLayerAvailability",
      "ecr:BatchGetImage",
      "ecr:CompleteLayerUpload",
      "ecr:DescribeImages",
      "ecr:GetDownloadUrlForLayer",
      "ecr:InitiateLayerUpload",
      "ecr:PutImage",
      "ecr:UploadLayerPart",
    ]
    resources = var.repository_arns
  }
}

resource "aws_iam_role_policy" "this" {
  name   = "build-and-push-images"
  role   = aws_iam_role.this.id
  policy = data.aws_iam_policy_document.this.json
}

# Each build names its context (a zip in the bucket), repository and tag; see the script.
resource "aws_codebuild_project" "this" {
  #checkov:skip=CKV_AWS_314:Logs go to CloudWatch Logs; S3 logs would duplicate them.
  #checkov:skip=CKV_AWS_147:Encrypted with the AWS managed key; a customer managed KMS key adds cost.
  #checkov:skip=CKV_AWS_316:Privileged mode is how CodeBuild runs docker build.
  name          = "${var.name}-image-builder"
  description   = "Builds a container image from a zipped context and pushes it to ECR"
  service_role  = aws_iam_role.this.arn
  build_timeout = 30

  artifacts {
    type = "NO_ARTIFACTS"
  }

  environment {
    compute_type    = "BUILD_GENERAL1_MEDIUM"
    image           = "aws/codebuild/amazonlinux-x86_64-standard:5.0"
    type            = "LINUX_CONTAINER"
    privileged_mode = true

    environment_variable {
      name  = "IMAGE_REPOSITORY"
      value = "set-per-build"
    }

    environment_variable {
      name  = "IMAGE_TAG"
      value = "set-per-build"
    }
  }

  source {
    type      = "S3"
    location  = "${aws_s3_bucket.source.id}/context.zip"
    buildspec = <<-YAML
      version: 0.2
      phases:
        pre_build:
          commands:
            # Zips made on Windows may lose the executable bit.
            - find . \( -name gradlew -o -name '*.sh' \) -exec chmod +x {} +
            - aws ecr get-login-password --region ${data.aws_region.current.name} | docker login --username AWS --password-stdin "$${IMAGE_REPOSITORY%%/*}"
        build:
          commands:
            - docker build -t "$IMAGE_REPOSITORY:$IMAGE_TAG" .
            - docker push "$IMAGE_REPOSITORY:$IMAGE_TAG"
    YAML
  }

  logs_config {
    cloudwatch_logs {
      group_name = aws_cloudwatch_log_group.this.name
    }
  }

  tags = var.tags
}
