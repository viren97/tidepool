package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.ResolvedService
import dev.tidepool.core.resolve.ServiceDatabase
import dev.tidepool.core.template.ValueTemplates
import dev.tidepool.core.tide.DataMode
import io.fabric8.kubernetes.api.model.ContainerBuilder
import io.fabric8.kubernetes.api.model.EnvVar
import io.fabric8.kubernetes.api.model.EnvVarBuilder
import io.fabric8.kubernetes.api.model.batch.v1.Job
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder

/**
 * Prepares a service's database before the service starts (MVP.md §5, backlog C7). One Job per
 * service, steps in order as init containers:
 *  1. `migrate`: the service image runs `requires.postgres.migrate`, with the service's rendered env.
 *  2. `copy-seed`: the service image copies the seed file (a path inside the image) to a shared volume.
 *  3. `seed`: a Postgres client loads it with `psql`, stopping at the first error.
 * Steps that don't apply are left out; with none, there is no Job.
 */
object MigrateJobManifests {
    const val SEED_DIR = "/tidepool-seed"

    fun name(service: String) = "$service-migrate"

    /**
     * @param env the service's rendered env vars (the migrate step sees what the service sees).
     * @param postgresImage image with `psql`, normally the env's Postgres image.
     */
    fun job(
        namespace: String,
        service: ResolvedService,
        database: ServiceDatabase,
        digest: String,
        env: Map<String, String>,
        postgresImage: String = PostgresSettings().image,
    ): Job? {
        val image = ServiceManifests.imageRef(service, digest)
        val seeding = database.data == DataMode.SEED && database.seed != null
        val steps = buildList {
            if (database.migrate.isNotEmpty()) {
                add(step("migrate", image).withCommand(database.migrate).withEnv(envVars(env)).build())
            }
            if (seeding) {
                add(step("copy-seed", image).withCommand("sh", "-ec", "cp '${database.seed}' $SEED_DIR/seed.sql").build())
                add(
                    step("seed", postgresImage)
                        .withCommand("psql", "-v", "ON_ERROR_STOP=1", "-h", PostgresManifests.NAME,
                            "-p", ValueTemplates.POSTGRES_PORT.toString(), "-d", database.database, "-f", "$SEED_DIR/seed.sql")
                        .withEnv(envVars(emptyMap()))
                        .build(),
                )
            }
        }
        if (steps.isEmpty()) return null
        val jobName = name(service.name)
        return JobBuilder()
            .withMetadata(Manifests.meta(jobName, namespace, jobName))
            .withNewSpec()
            .withBackoffLimit(2)
            .withTtlSecondsAfterFinished(3600)
            .withNewTemplate()
            .withNewMetadata().withLabels<String, String>(Manifests.labels(jobName)).endMetadata()
            .withNewSpec()
            .withRestartPolicy("Never")
            // A Job needs one main container: the last step runs as it, earlier ones as init containers.
            .withInitContainers(steps.dropLast(1))
            .withContainers(steps.last())
            .apply { if (seeding) addNewVolume().withName("seed").withNewEmptyDir().endEmptyDir().endVolume() }
            .endSpec()
            .endTemplate()
            .endSpec()
            .build()
    }

    private fun step(name: String, image: String): ContainerBuilder {
        val b = ContainerBuilder().withName(name).withImage(image)
        if (name != "migrate") b.addNewVolumeMount().withName("seed").withMountPath(SEED_DIR).endVolumeMount()
        return b
    }

    /** Rendered env plus Postgres credentials, as for the service itself. */
    private fun envVars(env: Map<String, String>): List<EnvVar> =
        env.map { (k, v) -> EnvVar(k, v, null) } +
            listOf("PGUSER" to PostgresManifests.USER_KEY, "PGPASSWORD" to PostgresManifests.PASSWORD_KEY)
                .filter { it.first !in env }
                .map { (name, key) ->
                    EnvVarBuilder().withName(name)
                        .withNewValueFrom().withNewSecretKeyRef().withName(PostgresManifests.SECRET).withKey(key).endSecretKeyRef().endValueFrom()
                        .build()
                }
}
