output "cluster_name" {
  value = aws_eks_cluster.this.name
}

output "cluster_endpoint" {
  value = aws_eks_cluster.this.endpoint
}

output "kubeconfig_command" {
  description = "MVP.md §6.2: point kubectl at the new cluster"
  value       = "aws eks update-kubeconfig --name ${aws_eks_cluster.this.name} --region ${var.region}"
}

output "vpc_id" {
  value = module.vpc.vpc_id
}

output "github_ecr_push_role_arn" {
  description = "aws-role-arn for the service repos' build.yml"
  value       = aws_iam_role.github_ecr_push.arn
}

output "ecr_repository_urls" {
  value = { for name, repo in aws_ecr_repository.service : name => repo.repository_url }
}

output "nlb_hostname" {
  value = local.nlb_hostname
}

output "certificate_arn" {
  value = aws_acm_certificate_validation.wildcard.certificate_arn
}

output "rds_endpoint" {
  value = aws_db_instance.tidepool.endpoint
}

output "tidepool_server_role_arn" {
  value = aws_iam_role.tidepool_server.arn
}

output "viewers_role_arn" {
  description = "Assume it, then `aws eks update-kubeconfig` for read-only kubectl (MVP.md §3.4)"
  value       = aws_iam_role.viewers.arn
}
