data "aws_region" "current" {}

data "aws_caller_identity" "current" {}

locals {
  account_id = data.aws_caller_identity.current.account_id
  region     = data.aws_region.current.name

  tenant_ecs_services_arn  = "arn:aws:ecs:${local.region}:${local.account_id}:service/${var.cluster_name}/paas-*"
  tenant_target_groups_arn = "arn:aws:elasticloadbalancing:${local.region}:${local.account_id}:targetgroup/paas-*/*"
  # listener/app/<lb>/<lb id>/<listener id> -> listener-rule/app/<lb>/<lb id>/<listener id>/<rule id>
  listener_rules_arn = "${replace(var.listener_arn, ":listener/", ":listener-rule/")}/*"

  # Tenant secrets are named paas/{tenantId}/{serviceId}/{NAME} (Phase 2). Secrets Manager adds a
  # random suffix to every ARN, hence the trailing wildcard.
  tenant_secrets_arn = "arn:aws:secretsmanager:${data.aws_region.current.name}:${data.aws_caller_identity.current.account_id}:secret:paas/*"

  # Add-ons (Phase 3, ADR 0021): RDS instances and their final snapshots are named paas-*, and
  # their credentials are the secrets paas/{tenantId}/addons/{addonId}.
  addon_instances_arn = "arn:aws:rds:${local.region}:${local.account_id}:db:paas-*"
  addon_snapshots_arn = "arn:aws:rds:${local.region}:${local.account_id}:snapshot:paas-*"
  addon_secrets_arn   = "arn:aws:secretsmanager:${local.region}:${local.account_id}:secret:paas/*/addons/*"
  security_groups_arn = "arn:aws:ec2:${local.region}:${local.account_id}:security-group/*"

  # Static sites (ADR 0024): CloudFront is global, so its ARNs have no region.
  distributions_arn = "arn:aws:cloudfront::${local.account_id}:distribution/*"
}

data "aws_iam_policy_document" "ecs_task_assume_role" {
  statement {
    effect = "Allow"

    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }

    actions = ["sts:AssumeRole"]
  }
}

resource "aws_iam_role" "ecs_execution" {
  name               = "${var.name}-ecs-execution"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_assume_role.json
  tags               = var.tags
}

resource "aws_iam_role_policy_attachment" "ecs_execution" {
  role       = aws_iam_role.ecs_execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

# ECS reads a task's secrets with the execution role when the task starts. The role is shared by
# every tenant service, so it can read every platform secret; a tenant still only receives the
# secrets named in its own task definition, and only the control plane writes task definitions
# (ADR 0017).
data "aws_iam_policy_document" "ecs_execution_secrets" {
  statement {
    sid       = "ReadTenantSecretsForTaskStartup"
    effect    = "Allow"
    actions   = ["secretsmanager:GetSecretValue"]
    resources = [local.tenant_secrets_arn]

    condition {
      test     = "StringEquals"
      variable = "secretsmanager:ResourceTag/managed-by"
      values   = ["paas"]
    }
  }
}

resource "aws_iam_role_policy" "ecs_execution_secrets" {
  name   = "${var.name}-ecs-execution-secrets"
  role   = aws_iam_role.ecs_execution.id
  policy = data.aws_iam_policy_document.ecs_execution_secrets.json
}

data "aws_iam_policy_document" "control_plane_assume_role" {
  statement {
    effect = "Allow"

    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }

    actions = ["sts:AssumeRole"]
  }

  # Phase 1 runs the control plane on a laptop. Trusting named principals lets it assume this
  # role and run with exactly the permissions below instead of the developer's own.
  dynamic "statement" {
    for_each = length(var.control_plane_trusted_principal_arns) > 0 ? [1] : []

    content {
      sid    = "LaptopControlPlane"
      effect = "Allow"

      principals {
        type        = "AWS"
        identifiers = var.control_plane_trusted_principal_arns
      }

      actions = ["sts:AssumeRole"]
    }
  }
}

resource "aws_iam_role" "control_plane" {
  name               = "${var.name}-control-plane"
  assume_role_policy = data.aws_iam_policy_document.control_plane_assume_role.json
  tags               = var.tags
}

data "aws_iam_policy_document" "control_plane" {
  #checkov:skip=CKV_AWS_111:Only Describe/List calls and RegisterTaskDefinition/DeregisterTaskDefinition, which have no resource-level permissions, use "*"; every other write is scoped to paas-* names or managed-by=paas tags.
  #checkov:skip=CKV_AWS_356:Same as CKV_AWS_111.

  # Reads, and the two task definition calls that IAM cannot scope to a resource.
  statement {
    sid    = "ReadComputeAndRegisterTaskDefinitions"
    effect = "Allow"
    actions = [
      "ecs:DescribeClusters",
      "ecs:DescribeServices",
      "ecs:DescribeTaskDefinition",
      "ecs:DescribeTasks",
      "ecs:ListTasks",
      "ecs:ListTagsForResource",
      "ecs:ListTaskDefinitions",
      "ecs:RegisterTaskDefinition",
      "ecs:DeregisterTaskDefinition",
    ]
    resources = ["*"]
  }

  # Tenant ECS services are named paas-<tenant>-<name>. The control plane's own service, in the
  # same cluster, is not, so the control plane can never change or delete itself.
  statement {
    sid       = "ManageTenantServicesOnly"
    effect    = "Allow"
    actions   = ["ecs:CreateService", "ecs:UpdateService", "ecs:DeleteService"]
    resources = [local.tenant_ecs_services_arn]
  }

  statement {
    sid     = "TagTenantComputeOnly"
    effect  = "Allow"
    actions = ["ecs:TagResource", "ecs:UntagResource"]
    resources = [
      local.tenant_ecs_services_arn,
      "arn:aws:ecs:${data.aws_region.current.name}:${data.aws_caller_identity.current.account_id}:task-definition/paas-*:*",
    ]
  }

  statement {
    sid    = "ReadLoadBalancing"
    effect = "Allow"
    actions = [
      "elasticloadbalancing:DescribeListeners",
      "elasticloadbalancing:DescribeRules",
      "elasticloadbalancing:DescribeTargetGroups",
      "elasticloadbalancing:DescribeTargetHealth",
      "elasticloadbalancing:DescribeTags",
    ]
    resources = ["*"]
  }

  # Target groups are named paas-<service id>.
  statement {
    sid    = "ManageTenantTargetGroupsOnly"
    effect = "Allow"
    actions = [
      "elasticloadbalancing:CreateTargetGroup",
      "elasticloadbalancing:DeleteTargetGroup",
      "elasticloadbalancing:ModifyTargetGroup",
      "elasticloadbalancing:ModifyTargetGroupAttributes",
      "elasticloadbalancing:AddTags",
      "elasticloadbalancing:RemoveTags",
    ]
    resources = [local.tenant_target_groups_arn]
  }

  # Rules on the platform listener: new ones must carry managed-by=paas, and only rules carrying
  # it can be changed or deleted. The control plane's own rule (Terraform's, managed-by=terraform)
  # and the listener's default action are out of reach.
  statement {
    sid       = "CreateTaggedTenantRules"
    effect    = "Allow"
    actions   = ["elasticloadbalancing:CreateRule"]
    resources = [var.listener_arn]

    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/managed-by"
      values   = ["paas"]
    }
  }

  statement {
    sid       = "TagRulesWhenCreated"
    effect    = "Allow"
    actions   = ["elasticloadbalancing:AddTags"]
    resources = [local.listener_rules_arn]

    condition {
      test     = "StringEquals"
      variable = "elasticloadbalancing:CreateAction"
      values   = ["CreateRule"]
    }
  }

  statement {
    sid       = "ManageTaggedTenantRulesOnly"
    effect    = "Allow"
    actions   = ["elasticloadbalancing:ModifyRule", "elasticloadbalancing:DeleteRule"]
    resources = [local.listener_rules_arn]

    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/managed-by"
      values   = ["paas"]
    }
  }

  statement {
    sid    = "ReadImages"
    effect = "Allow"
    actions = [
      "ecr:BatchGetImage",
      "ecr:DescribeImages",
      "ecr:DescribeRepositories",
      "ecr:GetDownloadUrlForLayer"
    ]
    resources = ["*"]
  }

  # Tenant secrets (Phase 2). Writes are limited to the paas/ name prefix and to secrets tagged
  # managed-by=paas; the control plane never reads a tenant's secret value back.
  statement {
    sid       = "CreateTaggedTenantSecrets"
    effect    = "Allow"
    actions   = ["secretsmanager:CreateSecret", "secretsmanager:TagResource"]
    resources = [local.tenant_secrets_arn]

    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/managed-by"
      values   = ["paas"]
    }
  }

  statement {
    sid       = "WriteAndDeleteOwnTenantSecrets"
    effect    = "Allow"
    actions   = ["secretsmanager:PutSecretValue", "secretsmanager:DeleteSecret"]
    resources = [local.tenant_secrets_arn]

    condition {
      test     = "StringEquals"
      variable = "secretsmanager:ResourceTag/managed-by"
      values   = ["paas"]
    }
  }

  # DescribeSecret runs before the secret exists, when no tag can match yet; it returns metadata
  # only, never the value.
  statement {
    sid       = "DescribeTenantSecrets"
    effect    = "Allow"
    actions   = ["secretsmanager:DescribeSecret"]
    resources = [local.tenant_secrets_arn]
  }

  statement {
    sid       = "ListSecretsForTeardown"
    effect    = "Allow"
    actions   = ["secretsmanager:ListSecrets"]
    resources = ["*"]
  }

  # The logs endpoint (Phase 2) reads container output, from this one log group only.
  statement {
    sid       = "ReadTenantServiceLogs"
    effect    = "Allow"
    actions   = ["logs:FilterLogEvents"]
    resources = ["${var.services_log_group_arn}:*"]
  }

  # --- Add-ons (Phase 3, ADR 0021) ----------------------------------------------------------

  # Creating an instance touches the instance (which must be tagged managed-by=paas at creation),
  # the add-on subnet group, and the default parameter and option groups.
  statement {
    sid       = "CreateTaggedAddonInstances"
    effect    = "Allow"
    actions   = ["rds:CreateDBInstance", "rds:AddTagsToResource"]
    resources = [local.addon_instances_arn]

    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/managed-by"
      values   = ["paas"]
    }
  }

  statement {
    sid     = "CreateAddonInstancesInTheAddonSubnetGroup"
    effect  = "Allow"
    actions = ["rds:CreateDBInstance"]
    resources = [
      "arn:aws:rds:${local.region}:${local.account_id}:subgrp:${var.addons_db_subnet_group_name}",
      "arn:aws:rds:${local.region}:${local.account_id}:pg:default.postgres*",
      "arn:aws:rds:${local.region}:${local.account_id}:og:default:postgres-*",
    ]
  }

  # Turning deletion protection off and deleting happen only after an admin confirmed the
  # deletion in the platform, and only for instances the platform tagged.
  statement {
    sid       = "ModifyAndDeleteOwnAddonInstances"
    effect    = "Allow"
    actions   = ["rds:ModifyDBInstance", "rds:DeleteDBInstance", "rds:CreateDBSnapshot"]
    resources = [local.addon_instances_arn]

    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/managed-by"
      values   = ["paas"]
    }
  }

  # The final snapshot taken by every deletion; snapshots are never deleted by the platform.
  statement {
    sid       = "TakeFinalSnapshots"
    effect    = "Allow"
    actions   = ["rds:CreateDBSnapshot", "rds:AddTagsToResource"]
    resources = [local.addon_snapshots_arn]
  }

  statement {
    sid       = "DescribeAddonInstances"
    effect    = "Allow"
    actions   = ["rds:DescribeDBInstances"]
    resources = ["*"]
  }

  # Each add-on has two security groups in the platform VPC, tagged at creation.
  statement {
    sid       = "CreateTaggedSecurityGroupsInThePlatformVpc"
    effect    = "Allow"
    actions   = ["ec2:CreateSecurityGroup"]
    resources = ["arn:aws:ec2:${local.region}:${local.account_id}:vpc/${var.vpc_id}"]
  }

  statement {
    sid       = "CreateSecurityGroupsOnlyWithTags"
    effect    = "Allow"
    actions   = ["ec2:CreateSecurityGroup"]
    resources = [local.security_groups_arn]

    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/managed-by"
      values   = ["paas"]
    }
  }

  statement {
    sid       = "TagSecurityGroupsWhenCreated"
    effect    = "Allow"
    actions   = ["ec2:CreateTags"]
    resources = [local.security_groups_arn]

    condition {
      test     = "StringEquals"
      variable = "ec2:CreateAction"
      values   = ["CreateSecurityGroup"]
    }
  }

  statement {
    sid       = "ManageOwnSecurityGroups"
    effect    = "Allow"
    actions   = ["ec2:AuthorizeSecurityGroupIngress", "ec2:DeleteSecurityGroup"]
    resources = [local.security_groups_arn]

    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/managed-by"
      values   = ["paas"]
    }
  }

  statement {
    sid       = "DescribeSecurityGroups"
    effect    = "Allow"
    actions   = ["ec2:DescribeSecurityGroups"]
    resources = ["*"]
  }

  # The one secret value the control plane reads: credentials it generated itself for an add-on,
  # to write the connection string once the instance exists. Tenants' own secrets stay write-only.
  statement {
    sid       = "ReadOwnAddonCredentials"
    effect    = "Allow"
    actions   = ["secretsmanager:GetSecretValue"]
    resources = [local.addon_secrets_arn]

    condition {
      test     = "StringEquals"
      variable = "secretsmanager:ResourceTag/managed-by"
      values   = ["paas"]
    }
  }

  # RDS creates its service-linked role on the first instance of an account.
  statement {
    sid       = "CreateTheRdsServiceLinkedRole"
    effect    = "Allow"
    actions   = ["iam:CreateServiceLinkedRole"]
    resources = ["arn:aws:iam::${local.account_id}:role/aws-service-role/rds.amazonaws.com/AWSServiceRoleForRDS"]

    condition {
      test     = "StringEquals"
      variable = "iam:AWSServiceName"
      values   = ["rds.amazonaws.com"]
    }
  }

  # Static sites (Phase 3 item 3, ADR 0024): builds under sites/ in one bucket, and one CloudFront
  # distribution per site. CloudFront cannot condition CreateDistribution on tags, so the tags are
  # enforced on TagResource, which CreateDistributionWithTags also needs; only distributions
  # tagged managed-by=paas can then be read, changed, invalidated or deleted. TagResource could
  # otherwise relabel another distribution as the platform's, so it is refused on anything tagged
  # differently, and the platform's own front door is denied outright.
  dynamic "statement" {
    for_each = var.sites_bucket_arn == null ? [] : [1]
    content {
      sid       = "WriteSiteBuilds"
      effect    = "Allow"
      actions   = ["s3:PutObject", "s3:DeleteObject"]
      resources = ["${var.sites_bucket_arn}/sites/*"]
    }
  }

  dynamic "statement" {
    for_each = var.sites_bucket_arn == null ? [] : [1]
    content {
      sid       = "ListSiteBuilds"
      effect    = "Allow"
      actions   = ["s3:ListBucket"]
      resources = [var.sites_bucket_arn]

      condition {
        test     = "StringLike"
        variable = "s3:prefix"
        values   = ["sites/*"]
      }
    }
  }

  dynamic "statement" {
    for_each = var.sites_bucket_arn == null ? [] : [1]
    content {
      sid     = "CreateSiteDistributions"
      effect  = "Allow"
      actions = ["cloudfront:CreateDistribution"]
      # The distribution has no ARN before it exists; IAM matches creation only against "*".
      resources = ["*"]
    }
  }

  dynamic "statement" {
    for_each = var.sites_bucket_arn == null ? [] : [1]
    content {
      sid       = "TagOnlyAsThePlatformAndOnlyItsOwn"
      effect    = "Allow"
      actions   = ["cloudfront:TagResource"]
      resources = [local.distributions_arn]

      condition {
        test     = "StringEquals"
        variable = "aws:RequestTag/managed-by"
        values   = ["paas"]
      }

      condition {
        test     = "StringEqualsIfExists"
        variable = "aws:ResourceTag/managed-by"
        values   = ["paas"]
      }
    }
  }

  dynamic "statement" {
    for_each = length(var.protected_distribution_arns) == 0 ? [] : [1]
    content {
      sid       = "NeverTouchThePlatformsFrontDoor"
      effect    = "Deny"
      actions   = ["cloudfront:*"]
      resources = var.protected_distribution_arns
    }
  }

  dynamic "statement" {
    for_each = var.sites_bucket_arn == null ? [] : [1]
    content {
      sid    = "ManageOwnSiteDistributions"
      effect = "Allow"
      actions = [
        "cloudfront:CreateInvalidation",
        "cloudfront:DeleteDistribution",
        "cloudfront:GetDistribution",
        "cloudfront:GetDistributionConfig",
        "cloudfront:GetInvalidation",
        "cloudfront:ListTagsForResource",
        "cloudfront:UpdateDistribution"
      ]
      resources = [local.distributions_arn]

      condition {
        test     = "StringEquals"
        variable = "aws:ResourceTag/managed-by"
        values   = ["paas"]
      }
    }
  }

  dynamic "statement" {
    for_each = var.sites_bucket_arn == null ? [] : [1]
    content {
      sid       = "FindSiteDistributions"
      effect    = "Allow"
      actions   = ["cloudfront:ListDistributions"]
      resources = ["*"]
    }
  }

  statement {
    sid       = "PassOnlyEcsTaskRoles"
    effect    = "Allow"
    actions   = ["iam:PassRole"]
    resources = [aws_iam_role.ecs_execution.arn]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ecs-tasks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role_policy" "control_plane" {
  name   = "${var.name}-control-plane-policy"
  role   = aws_iam_role.control_plane.id
  policy = data.aws_iam_policy_document.control_plane.json
}
