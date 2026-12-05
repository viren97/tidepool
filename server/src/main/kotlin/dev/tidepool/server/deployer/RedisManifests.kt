package dev.tidepool.server.deployer

import dev.tidepool.core.template.ValueTemplates
import io.fabric8.kubernetes.api.model.HasMetadata
import io.fabric8.kubernetes.api.model.IntOrString
import io.fabric8.kubernetes.api.model.Service
import io.fabric8.kubernetes.api.model.ServiceBuilder
import io.fabric8.kubernetes.api.model.apps.Deployment
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder

/**
 * The env's single Redis (MVP.md §2, backlog C4): a one-replica Deployment with no volume (env data
 * isn't kept) and a Service named `redis`, which `{{ redis.url }}` points at.
 */
object RedisManifests {
    const val NAME = "redis"
    const val DEFAULT_IMAGE = "redis:7-alpine"

    fun all(namespace: String, image: String = DEFAULT_IMAGE): List<HasMetadata> = listOf(service(namespace), deployment(namespace, image))

    fun service(namespace: String): Service = ServiceBuilder()
        .withMetadata(Manifests.meta(NAME, namespace, NAME))
        .withNewSpec()
        .withSelector<String, String>(Manifests.selector(NAME))
        .addNewPort().withName("redis").withPort(ValueTemplates.REDIS_PORT).withTargetPort(IntOrString(ValueTemplates.REDIS_PORT)).endPort()
        .endSpec()
        .build()

    fun deployment(namespace: String, image: String = DEFAULT_IMAGE): Deployment = DeploymentBuilder()
        .withMetadata(Manifests.meta(NAME, namespace, NAME))
        .withNewSpec()
        .withReplicas(1)
        .withNewSelector().withMatchLabels<String, String>(Manifests.selector(NAME)).endSelector()
        .withNewTemplate()
        .withNewMetadata().withLabels<String, String>(Manifests.labels(NAME)).endMetadata()
        .withNewSpec()
        .addNewContainer()
        .withName(NAME)
        .withImage(image)
        // No persistence: an env's cache starts empty.
        .withArgs("--save", "", "--appendonly", "no")
        .addNewPort().withName("redis").withContainerPort(ValueTemplates.REDIS_PORT).endPort()
        .withNewReadinessProbe()
        .withNewExec().withCommand("redis-cli", "ping").endExec()
        .withPeriodSeconds(5)
        .endReadinessProbe()
        .endContainer()
        .endSpec()
        .endTemplate()
        .endSpec()
        .build()
}
