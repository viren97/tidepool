# tidepool-server (Pod Identity: ECR read, its secrets) and tidepool-viewers (read-only kubectl), MVP.md §6.2.

data "aws_iam_policy_document" "tidepool_server" {
  statement {
    actions   = ["ecr:DescribeImages", "ecr:ListImages", "ecr:DescribeRepositories"]
    resources = [for repo in aws_ecr_repository.service : repo.arn]
  }

  statement {
    actions   = ["secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"]
    resources = concat([aws_secretsmanager_secret.rds.arn], [for s in aws_secretsmanager_secret.integrations : s.arn])
  }
}

resource "aws_iam_role" "tidepool_server" {
  name               = "tidepool-server"
  assume_role_policy = data.aws_iam_policy_document.pod_identity_assume.json
}

resource "aws_iam_role_policy" "tidepool_server" {
  name   = "tidepool-server"
  role   = aws_iam_role.tidepool_server.id
  policy = data.aws_iam_policy_document.tidepool_server.json
}

# The Helm chart (H6) installs the server as service account tidepool-server in namespace tidepool.
resource "aws_eks_pod_identity_association" "tidepool_server" {
  cluster_name    = aws_eks_cluster.this.name
  namespace       = "tidepool"
  service_account = "tidepool-server"
  role_arn        = aws_iam_role.tidepool_server.arn
}

data "aws_caller_identity" "current" {}

data "aws_iam_policy_document" "viewers_assume" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "AWS"
      identifiers = length(var.viewer_principals) > 0 ? var.viewer_principals : ["arn:aws:iam::${data.aws_caller_identity.current.account_id}:root"]
    }
  }
}

resource "aws_iam_role" "viewers" {
  name               = "tidepool-viewers"
  assume_role_policy = data.aws_iam_policy_document.viewers_assume.json
}

# Enough for `aws eks update-kubeconfig`.
resource "aws_iam_role_policy" "viewers" {
  name = "describe-cluster"
  role = aws_iam_role.viewers.id

  policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = "eks:DescribeCluster", Resource = aws_eks_cluster.this.arn }]
  })
}

resource "aws_eks_access_entry" "viewers" {
  cluster_name  = aws_eks_cluster.this.name
  principal_arn = aws_iam_role.viewers.arn
}

resource "aws_eks_access_policy_association" "viewers" {
  cluster_name  = aws_eks_cluster.this.name
  principal_arn = aws_iam_role.viewers.arn
  policy_arn    = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy"

  access_scope {
    type = "cluster"
  }

  depends_on = [aws_eks_access_entry.viewers]
}
