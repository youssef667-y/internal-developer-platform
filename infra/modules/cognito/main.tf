# Sign-in for the platform's users (Phase 2). Operators invite users and put them in groups:
#   - one role group:   admin, developer or viewer
#   - one tenant group: tenant-<name>, for the team the user belongs to
# The control plane reads both from the access token's cognito:groups claim (ADR 0018).

data "aws_region" "current" {}

data "aws_caller_identity" "current" {}

locals {
  # Hosted UI domain prefixes are global per region; a short hash of the account keeps ours unique
  # without putting the account id in it.
  domain_prefix = "${var.name}-${substr(sha1(data.aws_caller_identity.current.account_id), 0, 8)}"
  roles = {
    admin     = "Delete services, plus everything developers can do"
    developer = "Register, deploy, roll back, and change environment variables and secrets"
    viewer    = "Read services, revisions, deployments and configuration"
  }
}

# Users have a short user name (alice), and may also sign in with their email address. The user
# name is what access tokens carry, so it is what the audit log and Grafana show. With email as the
# username attribute instead, Cognito would put a generated UUID there. Changing this replaces
# the pool.
resource "aws_cognito_user_pool" "this" {
  name                     = var.name
  auto_verified_attributes = ["email"]
  alias_attributes         = ["email"]

  username_configuration {
    case_sensitive = false
  }
  mfa_configuration   = "OPTIONAL"
  deletion_protection = var.deletion_protection ? "ACTIVE" : "INACTIVE"

  # An internal platform: users are invited by an operator, nobody signs themselves up.
  admin_create_user_config {
    allow_admin_create_user_only = true
  }

  password_policy {
    minimum_length                   = 12
    require_lowercase                = true
    require_uppercase                = true
    require_numbers                  = true
    require_symbols                  = true
    temporary_password_validity_days = 3
  }

  software_token_mfa_configuration {
    enabled = true
  }

  account_recovery_setting {
    recovery_mechanism {
      name     = "verified_email"
      priority = 1
    }
  }

  tags = var.tags
}

resource "aws_cognito_user_pool_domain" "this" {
  domain       = local.domain_prefix
  user_pool_id = aws_cognito_user_pool.this.id
}

# The React UI: a public client (no secret) using the authorization code flow with PKCE.
resource "aws_cognito_user_pool_client" "ui" {
  name         = "${var.name}-ui"
  user_pool_id = aws_cognito_user_pool.this.id

  generate_secret                      = false
  allowed_oauth_flows_user_pool_client = true
  allowed_oauth_flows                  = ["code"]
  allowed_oauth_scopes                 = ["openid", "email", "profile"]
  supported_identity_providers         = ["COGNITO"]
  callback_urls                        = var.callback_urls
  logout_urls                          = var.logout_urls

  # SRP for the hosted UI; password auth only when enabled, for getting a token from a terminal.
  explicit_auth_flows = concat(
    ["ALLOW_REFRESH_TOKEN_AUTH", "ALLOW_USER_SRP_AUTH"],
    var.allow_cli_password_auth ? ["ALLOW_USER_PASSWORD_AUTH"] : []
  )

  prevent_user_existence_errors = "ENABLED"
  enable_token_revocation       = true
  access_token_validity         = 60
  id_token_validity             = 60
  refresh_token_validity        = 12

  token_validity_units {
    access_token  = "minutes"
    id_token      = "minutes"
    refresh_token = "hours"
  }
}

resource "aws_cognito_user_group" "role" {
  for_each = local.roles

  name         = each.key
  description  = each.value
  user_pool_id = aws_cognito_user_pool.this.id
}

resource "aws_cognito_user_group" "tenant" {
  for_each = toset(var.tenants)

  name         = "tenant-${each.key}"
  description  = "Members of the ${each.key} team"
  user_pool_id = aws_cognito_user_pool.this.id
}
