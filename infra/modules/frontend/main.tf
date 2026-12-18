# The React UI on S3 and CloudFront (Phase 2). One distribution, two origins:
#   /        -> the private S3 bucket (origin access control; the bucket is never public)
#   /api/*   -> the platform's ALB, with a secret header the control plane's listener rule needs
# The UI calls /api/... on its own domain: no CORS, no API URL in the build, and HTTPS from the
# browser to CloudFront with CloudFront's certificate. A CloudFront Function strips the /api prefix,
# so the control plane serves the same paths as everywhere else.

data "aws_cloudfront_cache_policy" "caching_optimized" {
  name = "Managed-CachingOptimized"
}

data "aws_cloudfront_origin_request_policy" "all_viewer_except_host" {
  name = "Managed-AllViewerExceptHostHeader"
}

data "aws_cloudfront_response_headers_policy" "security_headers" {
  name = "Managed-SecurityHeadersPolicy"
}

locals {
  s3_origin_id  = "ui"
  api_origin_id = "control-plane"
}

resource "aws_s3_bucket" "ui" {
  #checkov:skip=CKV_AWS_18:Access logging adds a second bucket; CloudFront is the only reader.
  #checkov:skip=CKV_AWS_144:Cross-region replication is not needed for a rebuildable static site.
  #checkov:skip=CKV_AWS_145:SSE-S3 encryption; a customer managed KMS key adds cost.
  #checkov:skip=CKV2_AWS_62:No event notifications are needed.
  #checkov:skip=CKV2_AWS_61:Every deploy replaces the files; old builds stay in Git.
  bucket_prefix = "${var.name}-ui-"
  # Only build output lives here, rebuilt by CD, so destroying the bucket loses nothing.
  force_destroy = true
  tags          = var.tags
}

resource "aws_s3_bucket_public_access_block" "ui" {
  bucket                  = aws_s3_bucket.ui.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "ui" {
  bucket = aws_s3_bucket.ui.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "ui" {
  bucket = aws_s3_bucket.ui.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_versioning" "ui" {
  bucket = aws_s3_bucket.ui.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "ui" {
  bucket = aws_s3_bucket.ui.id

  rule {
    id     = "expire-old-builds"
    status = "Enabled"
    filter {}

    noncurrent_version_expiration {
      noncurrent_days = 7
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
}

resource "aws_cloudfront_origin_access_control" "ui" {
  name                              = "${var.name}-ui"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

data "aws_iam_policy_document" "ui" {
  statement {
    sid       = "CloudFrontReadsTheUi"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.ui.arn}/*"]

    principals {
      type        = "Service"
      identifiers = ["cloudfront.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "AWS:SourceArn"
      values   = [aws_cloudfront_distribution.this.arn]
    }
  }
}

resource "aws_s3_bucket_policy" "ui" {
  bucket = aws_s3_bucket.ui.id
  policy = data.aws_iam_policy_document.ui.json
}

resource "aws_cloudfront_function" "strip_api_prefix" {
  name    = "${var.name}-strip-api-prefix"
  runtime = "cloudfront-js-2.0"
  comment = "/api/services -> /services, for the control plane"
  publish = true
  code    = <<-JS
    function handler(event) {
      var request = event.request;
      request.uri = request.uri.replace(/^\/api(?=\/|$)/, '') || '/';
      return request;
    }
  JS
}

# API responses are never cached: Spring Security sends Cache-Control: no-store, and the key
# includes the Authorization header, so no answer could ever be served to another user.
resource "aws_cloudfront_cache_policy" "api" {
  name        = "${var.name}-api"
  min_ttl     = 0
  default_ttl = 0
  max_ttl     = 1

  parameters_in_cache_key_and_forwarded_to_origin {
    enable_accept_encoding_gzip   = true
    enable_accept_encoding_brotli = true

    headers_config {
      header_behavior = "whitelist"
      headers {
        items = ["Authorization"]
      }
    }

    cookies_config {
      cookie_behavior = "none"
    }

    query_strings_config {
      query_string_behavior = "all"
    }
  }
}

resource "aws_cloudfront_distribution" "this" {
  #checkov:skip=CKV_AWS_68:AWS WAF costs at least $5 a month; the API authenticates every request.
  #checkov:skip=CKV2_AWS_47:See CKV_AWS_68.
  #checkov:skip=CKV_AWS_86:Access logs are not needed for the sandbox.
  #checkov:skip=CKV_AWS_310:A single origin per path; failover would need a second region.
  #checkov:skip=CKV_AWS_174:The default CloudFront certificate (no custom domain) cannot pin a TLS policy.
  #checkov:skip=CKV2_AWS_42:No custom domain in the sandbox; see CKV_AWS_174.
  #checkov:skip=CKV_AWS_374:No geo restriction for an internal tool.
  comment             = "${var.name}: UI and API"
  enabled             = true
  is_ipv6_enabled     = true
  http_version        = "http2and3"
  price_class         = "PriceClass_100"
  default_root_object = "index.html"

  origin {
    origin_id                = local.s3_origin_id
    domain_name              = aws_s3_bucket.ui.bucket_regional_domain_name
    origin_access_control_id = aws_cloudfront_origin_access_control.ui.id
  }

  origin {
    origin_id   = local.api_origin_id
    domain_name = var.alb_dns_name

    custom_origin_config {
      # The ALB has no certificate without a custom domain; see the threat model.
      origin_protocol_policy = "http-only"
      http_port              = 80
      https_port             = 443
      origin_ssl_protocols   = ["TLSv1.2"]
    }

    custom_header {
      name  = var.origin_header_name
      value = var.origin_header_value
    }
  }

  default_cache_behavior {
    target_origin_id           = local.s3_origin_id
    viewer_protocol_policy     = "redirect-to-https"
    allowed_methods            = ["GET", "HEAD", "OPTIONS"]
    cached_methods             = ["GET", "HEAD"]
    compress                   = true
    cache_policy_id            = data.aws_cloudfront_cache_policy.caching_optimized.id
    response_headers_policy_id = data.aws_cloudfront_response_headers_policy.security_headers.id
  }

  ordered_cache_behavior {
    path_pattern               = "/api/*"
    target_origin_id           = local.api_origin_id
    viewer_protocol_policy     = "https-only"
    allowed_methods            = ["GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE"]
    cached_methods             = ["GET", "HEAD"]
    compress                   = true
    cache_policy_id            = aws_cloudfront_cache_policy.api.id
    origin_request_policy_id   = data.aws_cloudfront_origin_request_policy.all_viewer_except_host.id
    response_headers_policy_id = data.aws_cloudfront_response_headers_policy.security_headers.id

    function_association {
      event_type   = "viewer-request"
      function_arn = aws_cloudfront_function.strip_api_prefix.arn
    }
  }

  restrictions {
    geo_restriction {
      restriction_type = "none"
    }
  }

  viewer_certificate {
    cloudfront_default_certificate = true
  }

  tags = var.tags
}

# Runtime settings for the UI (ui/src/config.ts), so one build works in every environment. CD
# uploads the build with --exclude config.json and never overwrites this file.
resource "aws_s3_object" "config" {
  bucket        = aws_s3_bucket.ui.id
  key           = "config.json"
  content_type  = "application/json"
  cache_control = "no-cache"
  content = jsonencode({
    apiBase    = "/api"
    cognito    = { domain = var.cognito_domain, clientId = var.cognito_client_id }
    grafanaUrl = var.grafana_url
  })
  tags = var.tags
}
