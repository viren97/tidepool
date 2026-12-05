package dev.tidepool.server.deployer

import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder

/**
 * Env isolation (MVP.md §3.2): pods accept traffic only from their own namespace and from Traefik,
 * so envs can't reach each other. Egress is left open (DNS, image pulls, external APIs).
 */
object NetworkPolicyManifests {
    const val NAME = "tidepool-isolation"
    const val DEFAULT_TRAEFIK_NAMESPACE = "traefik"

    /** Label every namespace gets from Kubernetes (1.22+), so no extra labelling of Traefik's namespace is needed. */
    private const val NAMESPACE_NAME_LABEL = "kubernetes.io/metadata.name"

    fun isolation(namespace: String, traefikNamespace: String = DEFAULT_TRAEFIK_NAMESPACE): NetworkPolicy =
        NetworkPolicyBuilder()
            .withNewMetadata().withName(NAME).withNamespace(namespace).withLabels<String, String>(TideLabels.managed).endMetadata()
            .withNewSpec()
            .withNewPodSelector().endPodSelector() // every pod in the namespace
            .withPolicyTypes("Ingress")
            .addNewIngress()
            .addNewFrom().withNewPodSelector().endPodSelector().endFrom() // same namespace
            .addNewFrom()
            .withNewNamespaceSelector().withMatchLabels<String, String>(mapOf(NAMESPACE_NAME_LABEL to traefikNamespace)).endNamespaceSelector()
            .endFrom()
            .endIngress()
            .endSpec()
            .build()
}
