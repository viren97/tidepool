package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.KafkaPlan
import dev.tidepool.core.template.ValueTemplates
import io.fabric8.kubernetes.api.model.EnvVar
import io.fabric8.kubernetes.api.model.HasMetadata
import io.fabric8.kubernetes.api.model.IntOrString
import io.fabric8.kubernetes.api.model.Service
import io.fabric8.kubernetes.api.model.ServiceBuilder
import io.fabric8.kubernetes.api.model.apps.StatefulSet
import io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder
import io.fabric8.kubernetes.api.model.batch.v1.Job
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder

/**
 * The env's single Kafka (MVP.md §2, backlog C5): one KRaft node acting as broker and controller,
 * a Service named `kafka` (what `{{ kafka.brokers }}` points at) and a Job that creates the topics
 * every service listed. Data lives in an `emptyDir`: env data isn't kept.
 */
object KafkaManifests {
    const val NAME = "kafka"
    const val TOPICS_JOB = "kafka-topics"
    const val DEFAULT_IMAGE = "apache/kafka:4.1.0"
    private const val CONTROLLER_PORT = 9093
    private const val DATA_DIR = "/var/lib/kafka/data"

    fun all(namespace: String, plan: KafkaPlan, image: String = DEFAULT_IMAGE): List<HasMetadata> =
        listOfNotNull(service(namespace), statefulSet(namespace, image), topicsJob(namespace, plan, image))

    fun service(namespace: String): Service = ServiceBuilder()
        .withMetadata(Manifests.meta(NAME, namespace, NAME))
        .withNewSpec()
        .withSelector<String, String>(Manifests.selector(NAME))
        .addNewPort().withName("kafka").withPort(ValueTemplates.KAFKA_PORT).withTargetPort(IntOrString(ValueTemplates.KAFKA_PORT)).endPort()
        .endSpec()
        .build()

    /** Broker settings for a single KRaft node, as env vars the `apache/kafka` image reads. */
    fun brokerEnv(namespace: String): Map<String, String> = linkedMapOf(
        "KAFKA_NODE_ID" to "1",
        "KAFKA_PROCESS_ROLES" to "broker,controller",
        "KAFKA_LISTENERS" to "PLAINTEXT://:${ValueTemplates.KAFKA_PORT},CONTROLLER://:$CONTROLLER_PORT",
        "KAFKA_ADVERTISED_LISTENERS" to "PLAINTEXT://$NAME.$namespace.svc:${ValueTemplates.KAFKA_PORT}",
        "KAFKA_CONTROLLER_LISTENER_NAMES" to "CONTROLLER",
        "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP" to "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT",
        "KAFKA_CONTROLLER_QUORUM_VOTERS" to "1@localhost:$CONTROLLER_PORT",
        "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR" to "1",
        "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR" to "1",
        "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR" to "1",
        "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS" to "0",
        "KAFKA_LOG_DIRS" to DATA_DIR,
        // The image defaults to -Xmx1G, over the namespace LimitRange default (512Mi): the broker gets OOMKilled.
        "KAFKA_HEAP_OPTS" to "-Xms256m -Xmx256m",
    )

    fun statefulSet(namespace: String, image: String = DEFAULT_IMAGE): StatefulSet = StatefulSetBuilder()
        .withMetadata(Manifests.meta(NAME, namespace, NAME))
        .withNewSpec()
        .withServiceName(NAME)
        .withReplicas(1)
        .withNewSelector().withMatchLabels<String, String>(Manifests.selector(NAME)).endSelector()
        .withNewTemplate()
        .withNewMetadata().withLabels<String, String>(Manifests.labels(NAME)).endMetadata()
        .withNewSpec()
        .addNewContainer()
        .withName(NAME)
        .withImage(image)
        .withEnv(brokerEnv(namespace).map { (k, v) -> EnvVar(k, v, null) })
        .addNewPort().withName("kafka").withContainerPort(ValueTemplates.KAFKA_PORT).endPort()
        .addNewPort().withName("controller").withContainerPort(CONTROLLER_PORT).endPort()
        .addNewVolumeMount().withName("data").withMountPath(DATA_DIR).endVolumeMount()
        .withNewReadinessProbe()
        .withNewTcpSocket().withPort(IntOrString(ValueTemplates.KAFKA_PORT)).endTcpSocket()
        .withPeriodSeconds(5)
        .endReadinessProbe()
        .endContainer()
        .addNewVolume().withName("data").withNewEmptyDir().endEmptyDir().endVolume()
        .endSpec()
        .endTemplate()
        .endSpec()
        .build()

    /** Shell script that creates each topic, idempotently. Topic names are checked by tide.yaml validation. */
    fun topicsScript(plan: KafkaPlan): String = plan.topics.joinToString("\n") { topic ->
        "/opt/kafka/bin/kafka-topics.sh --bootstrap-server $NAME:${ValueTemplates.KAFKA_PORT} --create --if-not-exists " +
            "--topic '$topic' --partitions 1 --replication-factor 1"
    }

    /** Null when no service lists topics. Retries until the broker is up (its readiness isn't waited for here). */
    fun topicsJob(namespace: String, plan: KafkaPlan, image: String = DEFAULT_IMAGE): Job? {
        if (plan.topics.isEmpty()) return null
        return JobBuilder()
            .withMetadata(Manifests.meta(TOPICS_JOB, namespace, TOPICS_JOB))
            .withNewSpec()
            .withBackoffLimit(10)
            .withTtlSecondsAfterFinished(3600)
            .withNewTemplate()
            .withNewMetadata().withLabels<String, String>(Manifests.labels(TOPICS_JOB)).endMetadata()
            .withNewSpec()
            .withRestartPolicy("OnFailure")
            .addNewContainer()
            .withName("create-topics")
            .withImage(image)
            .withCommand("sh", "-ec", topicsScript(plan))
            .endContainer()
            .endSpec()
            .endTemplate()
            .endSpec()
            .build()
    }
}
