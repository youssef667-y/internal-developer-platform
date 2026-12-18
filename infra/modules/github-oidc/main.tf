# GitHub Actions authenticates to AWS with short-lived OIDC tokens, so no access keys are stored
# anywhere. The role can only be assumed from this repository's main branch and its pull
# requests, and it can read the account (for terraform plan) but not change it.

resource "aws_iam_openid_connect_provider" "github" {
  url            = "https://token.actions.githubusercontent.com"
  client_id_list = ["sts.amazonaws.com"]

  tags = var.tags
}

data "aws_iam_policy_document" "trust" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRoleWithWebIdentity"]

    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.github.arn]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }

    condition {
      test     = "StringLike"
      variable = "token.actions.githubusercontent.com:sub"
      values = [
        "repo:${var.github_repository}:ref:refs/heads/main",
        "repo:${var.github_repository}:pull_request",
      ]
    }
  }
}

resource "aws_iam_role" "ci" {
  name                 = "${var.name}-github-ci"
  description          = "Assumed by GitHub Actions in ${var.github_repository} to run terraform plan"
  assume_role_policy   = data.aws_iam_policy_document.trust.json
  max_session_duration = 3600

  tags = var.tags
}

resource "aws_iam_role_policy_attachment" "read_only" {
  role       = aws_iam_role.ci.name
  policy_arn = "arn:aws:iam::aws:policy/ReadOnlyAccess"
}

# terraform plan reads the generator behind the CloudFront origin secret. GetRandomPassword only
# returns random characters; it reads and changes nothing in the account.
data "aws_iam_policy_document" "plan_random" {
  statement {
    sid       = "GenerateRandomValues"
    effect    = "Allow"
    actions   = ["secretsmanager:GetRandomPassword"]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "plan_random" {
  name   = "terraform-plan-random"
  role   = aws_iam_role.ci.id
  policy = data.aws_iam_policy_document.plan_random.json
}

# terraform plan reads the state and, with S3 native locking, writes and removes a lock file.
data "aws_iam_policy_document" "state" {
  count = var.state_bucket_name == "" ? 0 : 1

  statement {
    sid       = "ListStateBucket"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = ["arn:aws:s3:::${var.state_bucket_name}"]
  }

  statement {
    sid       = "ReadStateAndLock"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
    resources = ["arn:aws:s3:::${var.state_bucket_name}/*"]
  }
}

resource "aws_iam_role_policy" "state" {
  count = var.state_bucket_name == "" ? 0 : 1

  name   = "terraform-state"
  role   = aws_iam_role.ci.id
  policy = data.aws_iam_policy_document.state[0].json
}

# --- Deploy role (Phase 2, gated CD) --------------------------------------------------------------
# Only jobs that run in the GitHub environment "production" can assume it: the token's subject is
# then repo:<owner>/<name>:environment:production. The environment's required reviewers are the
# gate; a pull request or another branch can never deploy.

data "aws_iam_policy_document" "deploy_trust" {
  count = var.deploy == null ? 0 : 1

  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRoleWithWebIdentity"]

    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.github.arn]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:sub"
      values   = ["repo:${var.github_repository}:environment:production"]
    }
  }
}

resource "aws_iam_role" "deploy" {
  count = var.deploy == null ? 0 : 1

  name                 = "${var.name}-github-deploy"
  description          = "Assumed by the gated CD workflow of ${var.github_repository}"
  assume_role_policy   = data.aws_iam_policy_document.deploy_trust[0].json
  max_session_duration = 3600
  tags                 = var.tags
}

data "aws_iam_policy_document" "deploy" {
  count = var.deploy == null ? 0 : 1

  statement {
    sid       = "EcrLogin"
    effect    = "Allow"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"]
  }

  statement {
    sid    = "PushControlPlaneImage"
    effect = "Allow"
    actions = [
      "ecr:BatchCheckLayerAvailability",
      "ecr:BatchGetImage",
      "ecr:CompleteLayerUpload",
      "ecr:DescribeImages",
      "ecr:InitiateLayerUpload",
      "ecr:PutImage",
      "ecr:UploadLayerPart",
    ]
    resources = [var.deploy.ecr_repository_arn]
  }

  # Task definitions have no resource-level permissions for these two actions.
  statement {
    sid       = "TaskDefinitions"
    effect    = "Allow"
    actions   = ["ecs:DescribeTaskDefinition", "ecs:RegisterTaskDefinition"]
    resources = ["*"]
  }

  # New revisions keep the tags of the previous one (managed-by, project, environment).
  statement {
    sid       = "TagNewTaskDefinitions"
    effect    = "Allow"
    actions   = ["ecs:TagResource"]
    resources = ["*"]

    condition {
      test     = "StringEquals"
      variable = "ecs:CreateAction"
      values   = ["RegisterTaskDefinition"]
    }
  }

  statement {
    sid       = "RollOutControlPlane"
    effect    = "Allow"
    actions   = ["ecs:DescribeServices", "ecs:UpdateService"]
    resources = [var.deploy.ecs_service_arn]
  }

  statement {
    sid       = "PassControlPlaneRoles"
    effect    = "Allow"
    actions   = ["iam:PassRole"]
    resources = var.deploy.task_role_arns

    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ecs-tasks.amazonaws.com"]
    }
  }

  # The UI statements exist only when the UI is hosted on AWS (S3 and CloudFront).
  dynamic "statement" {
    for_each = var.deploy.ui_bucket_arn == null ? [] : [1]
    content {
      sid       = "UploadUi"
      effect    = "Allow"
      actions   = ["s3:ListBucket"]
      resources = [var.deploy.ui_bucket_arn]
    }
  }

  dynamic "statement" {
    for_each = var.deploy.ui_bucket_arn == null ? [] : [1]
    content {
      sid       = "UploadUiObjects"
      effect    = "Allow"
      actions   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
      resources = ["${var.deploy.ui_bucket_arn}/*"]
    }
  }

  dynamic "statement" {
    for_each = var.deploy.cloudfront_distribution_arn == null ? [] : [1]
    content {
      sid       = "InvalidateUi"
      effect    = "Allow"
      actions   = ["cloudfront:CreateInvalidation", "cloudfront:GetInvalidation", "cloudfront:GetDistribution"]
      resources = [var.deploy.cloudfront_distribution_arn]
    }
  }
}

resource "aws_iam_role_policy" "deploy" {
  count = var.deploy == null ? 0 : 1

  name   = "deploy-control-plane-and-ui"
  role   = aws_iam_role.deploy[0].id
  policy = data.aws_iam_policy_document.deploy[0].json
}
