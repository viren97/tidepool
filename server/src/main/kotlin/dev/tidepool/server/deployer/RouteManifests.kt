package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.ResolvedService
import io.fabric8.kubernetes.api.model.networking.v1.Ingress
import io.fabric8.kubernetes.api.model.networking.v1.IngressBuilder

/**
 * Public routes for exposed services (MVP.md §2, backlog C8): `https://<svc>-<namespace>.<baseDomain>`,
 * one DNS label so the ACM wildcard and one Route53 record cover every env. TLS ends at the NLB, so the
 * route itself is plain HTTP. Built as a standard Ingress with Traefik's ingress class, which Traefik
 * serves without needing its CRDs.
 */
object RouteManifests {
    const val DEFAULT_INGRESS_CLASS = "traefik"

    fun host(service: String, namespace: String, baseDomain: String) = "$service-$namespace.$baseDomain"

    fun url(service: String, namespace: String, baseDomain: String, scheme: String = "https") = "$scheme://${host(service, namespace, baseDomain)}"

    /** Null unless the service has `expose: true` and a port. */
    fun route(namespace: String, service: ResolvedService, baseDomain: String, ingressClass: String = DEFAULT_INGRESS_CLASS): Ingress? {
        val port = service.tide.port
        if (!service.tide.expose || port == null) return null
        val host = host(service.name, namespace, baseDomain)
        require(host.substringBefore('.').length <= 63) { "route label for ${service.name} in $namespace is longer than 63 chars" }
        return IngressBuilder()
            .withMetadata(Manifests.meta(service.name, namespace, service.name))
            .withNewSpec()
            .withIngressClassName(ingressClass)
            .addNewRule()
            .withHost(host)
            .withNewHttp()
            .addNewPath()
            .withPath("/")
            .withPathType("Prefix")
            .withNewBackend().withNewService().withName(service.name).withNewPort().withNumber(port).endPort().endService().endBackend()
            .endPath()
            .endHttp()
            .endRule()
            .endSpec()
            .build()
    }
}
