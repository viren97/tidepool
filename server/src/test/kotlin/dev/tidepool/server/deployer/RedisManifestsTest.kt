package dev.tidepool.server.deployer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RedisManifestsTest {

    @Test
    fun `service named redis on 6379 so the url template resolves`() {
        val svc = RedisManifests.service("orders-pr-42")
        assertEquals("redis", svc.metadata.name)
        assertEquals("orders-pr-42", svc.metadata.namespace)
        assertEquals(6379, svc.spec.ports.single().port)
        assertEquals(mapOf("app.kubernetes.io/name" to "redis"), svc.spec.selector)
    }

    @Test
    fun `deployment runs one redis without persistence`() {
        val dep = RedisManifests.deployment("orders-pr-42", image = "redis:7.4")
        assertEquals(1, dep.spec.replicas)
        val c = dep.spec.template.spec.containers.single()
        assertEquals("redis:7.4", c.image)
        assertEquals(listOf("--save", "", "--appendonly", "no"), c.args)
        assertEquals(listOf("redis-cli", "ping"), c.readinessProbe.exec.command)
        assertEquals(dep.spec.selector.matchLabels["app.kubernetes.io/name"], dep.spec.template.metadata.labels["app.kubernetes.io/name"])
        assertEquals("tidepool", dep.metadata.labels["app.kubernetes.io/managed-by"])
    }

    @Test
    fun `all returns service then deployment`() {
        assertEquals(listOf("Service", "Deployment"), RedisManifests.all("ns-1").map { it.kind })
    }
}
