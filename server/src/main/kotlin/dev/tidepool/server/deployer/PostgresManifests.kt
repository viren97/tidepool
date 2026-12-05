package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.PostgresPlan
import dev.tidepool.core.template.ValueTemplates
import io.fabric8.kubernetes.api.model.ConfigMap
import io.fabric8.kubernetes.api.model.ConfigMapBuilder
import io.fabric8.kubernetes.api.model.EnvFromSourceBuilder
import io.fabric8.kubernetes.api.model.HasMetadata
import io.fabric8.kubernetes.api.model.IntOrString
import io.fabric8.kubernetes.api.model.Quantity
import io.fabric8.kubernetes.api.model.Secret
import io.fabric8.kubernetes.api.model.SecretBuilder
import io.fabric8.kubernetes.api.model.Service
import io.fabric8.kubernetes.api.model.ServiceBuilder
import io.fabric8.kubernetes.api.model.apps.StatefulSet
import io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder

/** Settings for the env's Postgres. */
data class PostgresSettings(
    val image: String = "postgres:17-alpine",
    val storage: String = "2Gi",
    val user: String = "tidepool",
)

/**
 * The env's single Postgres (MVP.md §2, backlog C3): a StatefulSet with one volume, a Service named
 * `postgres` (what `{{ postgres.url }}` points at), a credentials Secret and an init script that
 * creates one database per service. The init script runs once, on the first start with an empty volume.
 */
object PostgresManifests {
    const val NAME = "postgres"
    const val SECRET = "postgres-credentials"
    const val INIT_CONFIG_MAP = "postgres-init"
    const val USER_KEY = "POSTGRES_USER"
    const val PASSWORD_KEY = "POSTGRES_PASSWORD"
    private const val INIT_DIR = "/docker-entrypoint-initdb.d"
    private const val DATA_DIR = "/var/lib/postgresql/data"

    fun all(namespace: String, plan: PostgresPlan, password: String, settings: PostgresSettings = PostgresSettings()): List<HasMetadata> =
        listOf(secret(namespace, password, settings), initScript(namespace, plan), service(namespace), statefulSet(namespace, settings))

    fun secret(namespace: String, password: String, settings: PostgresSettings = PostgresSettings()): Secret = SecretBuilder()
        .withMetadata(Manifests.meta(SECRET, namespace, NAME))
        .withType("Opaque")
        .withStringData<String, String>(mapOf(USER_KEY to settings.user, PASSWORD_KEY to password))
        .build()

    /** `CREATE DATABASE` per service. Names are already checked against `[a-z_][a-z0-9_]*` by tide.yaml validation. */
    fun initSql(plan: PostgresPlan): String =
        plan.databases.joinToString("\n", postfix = "\n") { "CREATE DATABASE \"${it.database}\";" }

    fun initScript(namespace: String, plan: PostgresPlan): ConfigMap = ConfigMapBuilder()
        .withMetadata(Manifests.meta(INIT_CONFIG_MAP, namespace, NAME))
        .withData<String, String>(mapOf("01-databases.sql" to initSql(plan)))
        .build()

    fun service(namespace: String): Service = ServiceBuilder()
        .withMetadata(Manifests.meta(NAME, namespace, NAME))
        .withNewSpec()
        .withSelector<String, String>(Manifests.selector(NAME))
        .addNewPort().withName("postgres").withPort(ValueTemplates.POSTGRES_PORT).withTargetPort(IntOrString(ValueTemplates.POSTGRES_PORT)).endPort()
        .endSpec()
        .build()

    fun statefulSet(namespace: String, settings: PostgresSettings = PostgresSettings()): StatefulSet = StatefulSetBuilder()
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
        .withImage(settings.image)
        .addNewPort().withName("postgres").withContainerPort(ValueTemplates.POSTGRES_PORT).endPort()
        .withEnvFrom(EnvFromSourceBuilder().withNewSecretRef().withName(SECRET).endSecretRef().build())
        .addNewEnv().withName("PGDATA").withValue("$DATA_DIR/pgdata").endEnv()
        .addNewVolumeMount().withName("data").withMountPath(DATA_DIR).endVolumeMount()
        .addNewVolumeMount().withName("init").withMountPath(INIT_DIR).withReadOnly(true).endVolumeMount()
        .withNewReadinessProbe()
        .withNewExec().withCommand("sh", "-c", "pg_isready -U \"\$POSTGRES_USER\" -h 127.0.0.1").endExec()
        .withPeriodSeconds(5)
        .endReadinessProbe()
        .endContainer()
        .addNewVolume().withName("init").withNewConfigMap().withName(INIT_CONFIG_MAP).endConfigMap().endVolume()
        .endSpec()
        .endTemplate()
        .addNewVolumeClaimTemplate()
        .withNewMetadata().withName("data").withLabels<String, String>(TideLabels.managed).endMetadata()
        .withNewSpec()
        .withAccessModes("ReadWriteOnce")
        .withNewResources().withRequests<String, Quantity>(mapOf("storage" to Quantity(settings.storage))).endResources()
        .endSpec()
        .endVolumeClaimTemplate()
        .endSpec()
        .build()
}
