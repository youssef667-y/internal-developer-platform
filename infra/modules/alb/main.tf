resource "aws_lb" "this" {
  #checkov:skip=CKV_AWS_91:Access logs need an S3 bucket and cost money; Phase 2 observability.
  #checkov:skip=CKV_AWS_150:Deletion protection would block the terraform destroy run after each work session.
  #checkov:skip=CKV2_AWS_20:No domain or certificate in Phase 1 (services use paas.local host names); HTTPS comes with a real domain.
  #checkov:skip=CKV2_AWS_28:WAF costs money per ACL and rule; out of scope for the dev sandbox.
  name                       = var.name
  internal                   = false
  load_balancer_type         = "application"
  security_groups            = [var.security_group_id]
  subnets                    = var.subnet_ids
  drop_invalid_header_fields = true

  tags = var.tags
}

resource "aws_lb_listener" "http" {
  #checkov:skip=CKV_AWS_2:HTTP only until Phase 2 brings a domain and an ACM certificate.
  #checkov:skip=CKV_AWS_103:No TLS listener yet, see CKV_AWS_2.
  load_balancer_arn = aws_lb.this.arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type = "fixed-response"

    fixed_response {
      content_type = "text/plain"
      message_body = "No Mini-PaaS service route exists for this request."
      status_code  = "404"
    }
  }

  tags = var.tags
}
