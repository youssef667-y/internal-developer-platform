# The platform's front door (Phase 2; UI moved to ECS by ADR 0023). One CloudFront distribution,
# both origins on the platform's ALB, each with its own secret header value:
#   /api/*   -> the control plane (the API's value; a CloudFront Function strips the /api prefix,
#               so the control plane serves the same paths as everywhere else)
#   /        -> the UI service, nginx on ECS (the UI's value)
# The ALB forwards on the header alone, so nothing reaches either service around CloudFront.
# CloudFront gives HTTPS with its own certificate: the ALB has none without a custom domain, and
# Cognito only redirects to HTTPS. The UI calls /api/... on its own domain: no CORS, no API URL in
# the build.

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
  ui_origin_id  = "ui"
  api_origin_id = "control-plane"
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
  #checkov:skip=CKV2_AWS_32:The managed security headers policy is attached to both behaviors.
  comment             = "${var.name}: UI and API"
  enabled             = true
  is_ipv6_enabled     = true
  http_version        = "http2and3"
  price_class         = "PriceClass_100"
  default_root_object = "index.html"

  origin {
    origin_id   = local.ui_origin_id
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
      value = var.ui_origin_header_value
    }
  }

  origin {
    origin_id   = local.api_origin_id
    domain_name = var.alb_dns_name

    custom_origin_config {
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

  # The UI: nginx sends Cache-Control (hashed assets for a year, everything else no-cache), and
  # CachingOptimized follows it. No viewer header reaches the origin.
  default_cache_behavior {
    target_origin_id           = local.ui_origin_id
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
