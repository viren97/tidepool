package dev.tidepool.server.deployer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NetworkPolicyManifestsTest {

    private val policy = NetworkPolicyManifests.isolation("orders-pr-42")

    @Test
    fun `applies to every pod of the env and only restricts ingress`() {
        assertEquals("orders-pr-42", policy.metadata.namespace)
        assertEquals("tidepool", policy.metadata.labels["app.kubernetes.io/managed-by"])
        assertTrue(policy.spec.podSelector.matchLabels.isNullOrEmpty())
        assertEquals(listOf("Ingress"), policy.spec.policyTypes)
        assertTrue(policy.spec.egress.isNullOrEmpty())
    }

    @Test
    fun `allows the same namespace and Traefik only`() {
        val from = policy.spec.ingress.single().from
        assertEquals(2, from.size)

        val sameNamespace = from[0]
        assertNull(sameNamespace.namespaceSelector)
        assertTrue(sameNamespace.podSelector.matchLabels.isNullOrEmpty())

        val traefik = from[1]
        assertNull(traefik.podSelector)
        assertEquals(mapOf("kubernetes.io/metadata.name" to "traefik"), traefik.namespaceSelector.matchLabels)
        assertTrue(policy.spec.ingress.single().ports.isNullOrEmpty())
    }

    @Test
    fun `traefik namespace is configurable`() {
        val custom = NetworkPolicyManifests.isolation("qa-7", traefikNamespace = "ingress")
        assertEquals("ingress", custom.spec.ingress.single().from[1].namespaceSelector.matchLabels["kubernetes.io/metadata.name"])
    }
}
