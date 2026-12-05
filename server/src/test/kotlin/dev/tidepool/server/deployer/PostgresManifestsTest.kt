package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.PostgresPlan
import dev.tidepool.core.resolve.ServiceDatabase
import dev.tidepool.core.tide.DataMode
import io.fabric8.kubernetes.api.model.Quantity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PostgresManifestsTest {

    private val plan = PostgresPlan(
        listOf(
            ServiceDatabase("payments-api", "payments", DataMode.EMPTY, emptyList(), null),
            ServiceDatabase("orders-api", "orders", DataMode.SEED, listOf("./bin/migrate", "up"), "seed/orders.sql"),
        ),
    )

    @Test
    fun `init script creates one database per service`() {
        assertEquals("CREATE DATABASE \"payments\";\nCREATE DATABASE \"orders\";\n", PostgresManifests.initSql(plan))
        val cm = PostgresManifests.initScript("orders-pr-42", plan)
        assertEquals("postgres-init", cm.metadata.name)
        assertEquals(PostgresManifests.initSql(plan), cm.data["01-databases.sql"])
    }

    @Test
    fun `credentials secret`() {
        val secret = PostgresManifests.secret("orders-pr-42", "s3cret")
        assertEquals("postgres-credentials", secret.metadata.name)
        assertEquals(mapOf("POSTGRES_USER" to "tidepool", "POSTGRES_PASSWORD" to "s3cret"), secret.stringData)
    }

    @Test
    fun `service named postgres on 5432 so the url template resolves`() {
        val svc = PostgresManifests.service("orders-pr-42")
        assertEquals("postgres", svc.metadata.name)
        assertEquals("orders-pr-42", svc.metadata.namespace)
        assertEquals(5432, svc.spec.ports.single().port)
        assertEquals(mapOf("app.kubernetes.io/name" to "postgres"), svc.spec.selector)
    }

    @Test
    fun `stateful set mounts the init script, credentials and a volume`() {
        val sts = PostgresManifests.statefulSet("orders-pr-42", PostgresSettings(storage = "5Gi"))
        val pod = sts.spec.template.spec
        val container = pod.containers.single()
        assertEquals("postgres:17-alpine", container.image)
        assertEquals("postgres-credentials", container.envFrom.single().secretRef.name)
        assertEquals(
            mapOf("data" to "/var/lib/postgresql/data", "init" to "/docker-entrypoint-initdb.d"),
            container.volumeMounts.associate { it.name to it.mountPath },
        )
        assertEquals("postgres-init", pod.volumes.single { it.name == "init" }.configMap.name)
        assertEquals(Quantity("5Gi"), sts.spec.volumeClaimTemplates.single().spec.resources.requests["storage"])
        assertEquals(sts.spec.selector.matchLabels, sts.spec.template.metadata.labels.filterKeys { it == "app.kubernetes.io/name" })
        assertEquals("tidepool", sts.metadata.labels["app.kubernetes.io/managed-by"])
    }

    @Test
    fun `all returns the objects in apply order`() {
        val kinds = PostgresManifests.all("ns-1", plan, "pw").map { it.kind }
        assertEquals(listOf("Secret", "ConfigMap", "Service", "StatefulSet"), kinds)
    }
}
