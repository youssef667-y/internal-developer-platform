# Static sites of tenant applications (Phase 3 item 3, ADR 0024). The control plane creates one
# CloudFront distribution per site at runtime; this module holds what they share:
#   - one private bucket, every build under sites/<siteId>/<revisionId>/, never public: CloudFront
#     reads it through an origin access control
#   - the SPA function: app routes (no file extension) get index.html, so client-side routing works
#   - the API function: /api/notes reaches the site's web service as /notes
# Sites have no custom domain: each is served at its own *.cloudfront.net address, with
# CloudFront's certificate.

data "aws_caller_identity" "current" {}

resource "aws_s3_bucket" "sites" {
  #checkov:skip=CKV_AWS_18:Access logging adds a second bucket; CloudFront is the only reader.
  #checkov:skip=CKV_AWS_144:Cross-region replication is not needed: builds can be uploaded again.
  #checkov:skip=CKV_AWS_145:SSE-S3 encryption; a customer managed KMS key adds cost.
  #checkov:skip=CKV2_AWS_62:No event notifications are needed.
  #checkov:skip=CKV_AWS_21:Builds are never overwritten (each has its own prefix), and deleting a site must really delete its files.
  #checkov:skip=CKV2_AWS_61:Builds live as long as their site; the control plane deletes them with it.
  bucket_prefix = "${var.name}-sites-"
  # Only uploaded builds live here, so destroying the environment may remove them.
  force_destroy = true
  tags          = var.tags
}

resource "aws_s3_bucket_public_access_block" "sites" {
  bucket                  = aws_s3_bucket.sites.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "sites" {
  bucket = aws_s3_bucket.sites.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "sites" {
  bucket = aws_s3_bucket.sites.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_cloudfront_origin_access_control" "sites" {
  name                              = "${var.name}-sites"
  description                       = "Static sites read their builds from the sites bucket"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

# Any distribution of this account may read builds: sites' distributions are created at runtime,
# so their ARNs are not known here. Each one's origin path is its own site's prefix.
data "aws_iam_policy_document" "sites" {
  statement {
    sid       = "CloudFrontReadsSiteBuilds"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.sites.arn}/sites/*"]

    principals {
      type        = "Service"
      identifiers = ["cloudfront.amazonaws.com"]
    }

    condition {
      test     = "StringLike"
      variable = "AWS:SourceArn"
      values   = ["arn:aws:cloudfront::${data.aws_caller_identity.current.account_id}:distribution/*"]
    }
  }

  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.sites.arn, "${aws_s3_bucket.sites.arn}/*"]

    principals {
      type        = "*"
      identifiers = ["*"]
    }

    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

resource "aws_s3_bucket_policy" "sites" {
  bucket = aws_s3_bucket.sites.id
  policy = data.aws_iam_policy_document.sites.json

  depends_on = [aws_s3_bucket_public_access_block.sites]
}

resource "aws_cloudfront_function" "spa" {
  name    = "${var.name}-sites-spa"
  runtime = "cloudfront-js-2.0"
  comment = "App routes without a file extension get index.html"
  publish = true
  code    = <<-JS
    function handler(event) {
      var request = event.request;
      var last = request.uri.split('/').pop();
      if (last.indexOf('.') === -1) {
        request.uri = '/index.html';
      }
      return request;
    }
  JS
}

resource "aws_cloudfront_function" "strip_api_prefix" {
  name    = "${var.name}-sites-strip-api-prefix"
  runtime = "cloudfront-js-2.0"
  comment = "/api/notes -> /notes, for a site's web service"
  publish = true
  code    = <<-JS
    function handler(event) {
      var request = event.request;
      request.uri = request.uri.replace(/^\/api(?=\/|$)/, '') || '/';
      return request;
    }
  JS
}
