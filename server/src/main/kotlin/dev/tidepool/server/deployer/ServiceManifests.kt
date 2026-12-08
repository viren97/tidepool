package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.InfraPlan
import dev.tidepool.core.resolve.ResolvedService
import dev.tidepool.core.template.ServiceEndpoint
import dev.tidepool.core.template.TemplateContext
import io.fabric8.kubernetes.api.model.Container
import io.fabric8.kubernetes.api.model.ContainerBuilder
import io.fabric8.kubernetes.api.model.EnvVar
import io.fabric8.kubernetes.api.model.EnvVarBuilder
import io.fabric8.kubernetes.api.model.HasMetadata
import io.fabric8.kubernetes.api.model.IntOrString
import io.fabric8.kubernetes.api.model.Quantity
import io.fabric8.kubernetes.api.model.Service
import io.fabric8.kubernetes.api.model.ServiceBuilder
import io.fabric8.kubernetes.api.model.apps.Deployment
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder

/**
 * A service of the env from its `tide.yaml` (MVP.md §5, backlog C6): a Deployment running the image
 * pinned by digest, with rendered env vars, probes and resources, plus a Service when it has a port.
 */
object ServiceManifests {
    const val TAG_ANNOTATION = "tidepool.io/tag"

    /** What `{{ … }}` templates in [service]'s env can see, in this env. */
    fun templateContext(service: ResolvedService, all: List<ResolvedService>, infra: InfraPlan, namespace: String, baseDomain: String, urlScheme: String = "https") =
        TemplateContext(
            namespace = namespace,
            baseDomain = baseDomain,
            postgresDatabase = service.tide.requires.postgres?.database,
            kafka = infra.kafka != null,
            redis = infra.redis,
            services = all.associate { it.name to ServiceEndpoint(it.tide.port, it.tide.expose) },
            urlScheme = urlScheme,
        )

    /**
     * @param env the service's env vars with templates already rendered.
     * @param digest `sha256:…` of the image tag, from the registry.
     */
    fun all(namespace: String, service: ResolvedService, digest: String, env: Map<String, String>): List<HasMetadata> =
        listOfNotNull(service(namespace, service), deployment(namespace, service, digest, env))

    fun service(namespace: String, service: ResolvedService): Service? {
        val port = service.tide.port ?: return null
        return ServiceBuilder()
            .withMetadata(Manifests.meta(service.name, namespace, service.name))
            .withNewSpec()
            .withSelector<String, String>(Manifests.selector(service.name))
            .addNewPort().withName("http").withPort(port).withTargetPort(IntOrString(port)).endPort()
            .endSpec()
            .build()
    }

    fun deployment(namespace: String, service: ResolvedService, digest: String, env: Map<String, String>): Deployment {
        val meta = Manifests.meta(service.name, namespace, service.name).apply { annotations = mapOf(TAG_ANNOTATION to service.tag) }
        return DeploymentBuilder()
            .withMetadata(meta)
            .withNewSpec()
            .withReplicas(1)
            .withNewSelector().withMatchLabels<String, String>(Manifests.selector(service.name)).endSelector()
            .withNewTemplate()
            .withNewMetadata().withLabels<String, String>(Manifests.labels(service.name)).endMetadata()
            .withNewSpec()
            .withContainers(container(service, digest, env))
            .endSpec()
            .endTemplate()
            .endSpec()
            .build()
    }

    /** `<repo>@sha256:…`: deploys are pinned to the digest, never to a moving tag (MVP.md §2). */
    fun imageRef(service: ResolvedService, digest: String) = "${service.tide.image}@$digest"

    private fun container(service: ResolvedService, digest: String, env: Map<String, String>): Container {
        val tide = service.tide
        val builder = ContainerBuilder()
            .withName(service.name)
            .withImage(imageRef(service, digest))
            .withEnv(envVars(service, env))
        tide.port?.let { builder.addNewPort().withName("http").withContainerPort(it).endPort() }
        if (tide.port != null && tide.health != null) {
            builder.withNewReadinessProbe()
                .withNewHttpGet().withPath(tide.health).withPort(IntOrString(tide.port)).endHttpGet()
                .withPeriodSeconds(5).withFailureThreshold(3)
                .endReadinessProbe()
            builder.withNewLivenessProbe()
                .withNewHttpGet().withPath(tide.health).withPort(IntOrString(tide.port)).endHttpGet()
                .withInitialDelaySeconds(60).withPeriodSeconds(10).withFailureThreshold(6)
                .endLivenessProbe()
        }
        tide.resources?.let { r ->
            val amounts = buildMap {
                r.cpu?.let { put("cpu", Quantity(it)) }
                r.memory?.let { put("memory", Quantity(it)) }
            }
            if (amounts.isNotEmpty()) builder.withNewResources().withRequests<String, Quantity>(amounts).withLimits<String, Quantity>(amounts).endResources()
        }
        return builder.build()
    }

    /** Rendered `env` in `tide.yaml` order, plus Postgres credentials (not part of `{{ postgres.url }}`) for services using it. */
    private fun envVars(service: ResolvedService, env: Map<String, String>): List<EnvVar> {
        val vars = env.map { (k, v) -> EnvVar(k, v, null) }.toMutableList()
        if (service.tide.requires.postgres != null) {
            listOf("PGUSER" to PostgresManifests.USER_KEY, "PGPASSWORD" to PostgresManifests.PASSWORD_KEY)
                .filter { (name, _) -> name !in env }
                .forEach { (name, key) ->
                    vars += EnvVarBuilder().withName(name)
                        .withNewValueFrom().withNewSecretKeyRef().withName(PostgresManifests.SECRET).withKey(key).endSecretKeyRef().endValueFrom()
                        .build()
                }
        }
        return vars
    }
}
