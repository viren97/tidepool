package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.KafkaPlan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class KafkaManifestsTest {

    private val plan = KafkaPlan(listOf("order-created", "order-paid"))

    @Test
    fun `service named kafka on 9092 so the brokers template resolves`() {
        val svc = KafkaManifests.service("orders-pr-42")
        assertEquals("kafka", svc.metadata.name)
        assertEquals(9092, svc.spec.ports.single().port)
        assertEquals(mapOf("app.kubernetes.io/name" to "kafka"), svc.spec.selector)
    }

    @Test
    fun `single KRaft node advertises the namespaced service address`() {
        val sts = KafkaManifests.statefulSet("orders-pr-42")
        val c = sts.spec.template.spec.containers.single()
        val env = c.env.associate { it.name to it.value }
        assertEquals("broker,controller", env["KAFKA_PROCESS_ROLES"])
        assertEquals("PLAINTEXT://kafka.orders-pr-42.svc:9092", env["KAFKA_ADVERTISED_LISTENERS"])
        assertEquals("1@localhost:9093", env["KAFKA_CONTROLLER_QUORUM_VOTERS"])
        assertEquals("1", env["KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR"])
        // Fits the namespace LimitRange default (512Mi); the image default -Xmx1G gets OOMKilled.
        assertEquals("-Xms256m -Xmx256m", env["KAFKA_HEAP_OPTS"])
        assertEquals(1, sts.spec.replicas)
        assertEquals(9092, c.readinessProbe.tcpSocket.port.intVal)
        assertEquals("data", sts.spec.template.spec.volumes.single { it.emptyDir != null }.name)
    }

    @Test
    fun `topics job creates every topic idempotently`() {
        val job = KafkaManifests.topicsJob("orders-pr-42", plan)!!
        val c = job.spec.template.spec.containers.single()
        assertEquals("sh", c.command[0])
        assertEquals(
            "/opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --create --if-not-exists --topic 'order-created' --partitions 1 --replication-factor 1\n" +
                "/opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --create --if-not-exists --topic 'order-paid' --partitions 1 --replication-factor 1",
            c.command[2],
        )
        assertEquals("OnFailure", job.spec.template.spec.restartPolicy)
        assertEquals(10, job.spec.backoffLimit)
    }

    @Test
    fun `no topics means no job`() {
        assertNull(KafkaManifests.topicsJob("ns-1", KafkaPlan(emptyList())))
        assertEquals(listOf("Service", "StatefulSet"), KafkaManifests.all("ns-1", KafkaPlan(emptyList())).map { it.kind })
        assertEquals(listOf("Service", "StatefulSet", "Job"), KafkaManifests.all("ns-1", plan).map { it.kind })
    }
}
