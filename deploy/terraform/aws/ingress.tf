# One NLB for every env: TLS ends at the NLB with the ACM wildcard cert, Traefik routes by host header
# (`<svc>-<namespace>.<base_domain>`, MVP.md §2 "Why these AWS pieces"; backlog H4).

data "aws_route53_zone" "this" {
  name = var.hosted_zone
}

resource "aws_acm_certificate" "wildcard" {
  domain_name               = var.base_domain
  subject_alternative_names = ["*.${var.base_domain}"]
  validation_method         = "DNS"

  lifecycle {
    create_before_destroy = true
  }
}

# The apex and the wildcard share one validation record; allow_overwrite lets both entries write it.
resource "aws_route53_record" "cert_validation" {
  for_each = {
    for o in aws_acm_certificate.wildcard.domain_validation_options : o.domain_name => o
  }

  zone_id         = data.aws_route53_zone.this.zone_id
  name            = each.value.resource_record_name
  type            = each.value.resource_record_type
  records         = [each.value.resource_record_value]
  ttl             = 300
  allow_overwrite = true
}

resource "aws_acm_certificate_validation" "wildcard" {
  certificate_arn         = aws_acm_certificate.wildcard.arn
  validation_record_fqdns = [for r in aws_route53_record.cert_validation : r.fqdn]
}

resource "helm_release" "traefik" {
  name             = "traefik"
  repository       = "https://traefik.github.io/charts"
  chart            = "traefik"
  version          = var.traefik_chart_version
  namespace        = "traefik"
  create_namespace = true

  # The NLB sends decrypted traffic to the websecure entry point, so Traefik itself serves plain HTTP there.
  values = [yamlencode({
    ingressClass = { enabled = true, isDefaultClass = true, name = "traefik" }

    service = {
      annotations = {
        "service.beta.kubernetes.io/aws-load-balancer-type"             = "nlb"
        "service.beta.kubernetes.io/aws-load-balancer-ssl-cert"         = aws_acm_certificate_validation.wildcard.certificate_arn
        "service.beta.kubernetes.io/aws-load-balancer-ssl-ports"        = "websecure"
        "service.beta.kubernetes.io/aws-load-balancer-backend-protocol" = "tcp"
      }
    }

    ports = {
      websecure = { tls = { enabled = false } }
    }
  })]

  depends_on = [aws_eks_node_group.default, aws_eks_addon.core]
}

data "kubernetes_service_v1" "traefik" {
  metadata {
    name      = "traefik"
    namespace = "traefik"
  }

  depends_on = [helm_release.traefik]
}

locals {
  nlb_hostname = data.kubernetes_service_v1.traefik.status[0].load_balancer[0].ingress[0].hostname
}

# `tide.acme.dev` (the Tidepool UI's parent) and `*.tide.acme.dev` (every env URL) point at the NLB.
resource "aws_route53_record" "envs" {
  for_each = toset([var.base_domain, "*.${var.base_domain}"])

  zone_id = data.aws_route53_zone.this.zone_id
  name    = each.value
  type    = "CNAME"
  ttl     = 300
  records = [local.nlb_hostname]
}
