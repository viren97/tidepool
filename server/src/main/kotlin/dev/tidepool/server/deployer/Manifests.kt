package dev.tidepool.server.deployer

import io.fabric8.kubernetes.api.model.ObjectMeta
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder

/** Metadata shared by every object Tidepool creates inside an env. */
object Manifests {
    const val NAME_LABEL = "app.kubernetes.io/name"

    /** Pod selector for a component (`postgres`, `orders-api`, …). */
    fun selector(component: String): Map<String, String> = mapOf(NAME_LABEL to component)

    /** Labels for a component's objects and pods. */
    fun labels(component: String): Map<String, String> = TideLabels.managed + selector(component)

    fun meta(name: String, namespace: String, component: String): ObjectMeta = ObjectMetaBuilder()
        .withName(name)
        .withNamespace(namespace)
        .withLabels<String, String>(labels(component))
        .build()
}
