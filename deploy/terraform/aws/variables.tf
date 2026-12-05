variable "region" {
  description = "AWS region for everything Tidepool runs on"
  type        = string
}

variable "cluster_name" {
  description = "EKS cluster name; also prefixes the IAM roles"
  type        = string
  default     = "tidepool"
}

variable "kubernetes_version" {
  type    = string
  default = "1.33"
}

variable "vpc_cidr" {
  type    = string
  default = "10.40.0.0/16"
}

variable "node_instance_types" {
  description = "Env workloads run here; an env with Postgres, Kafka, Redis and three services needs about 2 vCPU / 4 GiB"
  type        = list(string)
  default     = ["m6i.xlarge"]
}

variable "node_min_size" {
  type    = number
  default = 1
}

variable "node_max_size" {
  description = "Upper bound for the Cluster Autoscaler"
  type        = number
  default     = 8
}

variable "node_disk_size" {
  type    = number
  default = 50
}

variable "cluster_autoscaler_chart_version" {
  type    = string
  default = "9.46.6"
}

variable "github_org" {
  description = "GitHub org whose repos may push images (OIDC trust for github-ecr-push)"
  type        = string
}

variable "ecr_repos" {
  description = "One ECR repository per service, named like the service"
  type        = list(string)
}

variable "pr_tag_expiry_days" {
  description = "pr-* images are deleted this many days after they were pushed"
  type        = number
  default     = 14
}

variable "create_github_oidc_provider" {
  description = "Set false if the account already has the token.actions.githubusercontent.com provider"
  type        = bool
  default     = true
}

variable "hosted_zone" {
  description = "Existing Route53 zone, e.g. acme.dev"
  type        = string
}

variable "base_domain" {
  description = "Env URLs live under it as <svc>-<namespace>.<base_domain>. Must be a subdomain of hosted_zone (its records are CNAMEs)"
  type        = string
}

variable "traefik_chart_version" {
  type    = string
  default = "37.1.1"
}

variable "rds_instance_class" {
  description = "Tidepool's own state is small (MVP.md §2)"
  type        = string
  default     = "db.t4g.micro"
}

variable "rds_engine_version" {
  type    = string
  default = "17"
}

variable "viewer_principals" {
  description = "IAM principals allowed to assume tidepool-viewers; empty means any principal in this account allowed by its own IAM policy"
  type        = list(string)
  default     = []
}
