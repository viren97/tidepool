package dev.tidepool.server.deployer

import io.fabric8.kubernetes.api.model.LimitRange
import io.fabric8.kubernetes.api.model.LimitRangeBuilder
import io.fabric8.kubernetes.api.model.Namespace
import io.fabric8.kubernetes.api.model.NamespaceBuilder
import io.fabric8.kubernetes.api.model.Quantity
import io.fabric8.kubernetes.api.model.ResourceQuota
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder
import java.time.Instant

/** Labels and annotations Tidepool puts on what it creates (MVP.md §3.2, §3.5). */
object TideLabels {
    const val MANAGED_BY = "app.kubernetes.io/managed-by"
    const val MANAGED_BY_VALUE = "tidepool"
    const val OWNER = "tidepool.io/owner"
    const val EXPIRES_AT = "tidepool.io/expires-at"
    const val SERVICES = "tidepool.io/services"
    const val SLACK_THREAD = "tidepool.io/slack-thread"
    const val SCHEDULE = "tidepool.io/schedule"
    const val RECREATE_MORNING = "tidepool.io/recreate-morning"
    const val KEEP_UNTIL = "tidepool.io/keep-until"

    /** Every object of an env carries this, so `kubectl get … -l` finds Tidepool's objects. */
    val managed: Map<String, String> = mapOf(MANAGED_BY to MANAGED_BY_VALUE)

    private val notLabelChar = Regex("[^A-Za-z0-9_.-]+")

    /** A Slack handle made safe as a label value: letters, digits, `_ . -`, at most 63, alphanumeric at both ends. */
    fun labelValue(s: String): String = s.replace(notLabelChar, "-").take(63).trim('-', '_', '.')
}

/** One deployed service image, as shown in the `tidepool.io/services` annotation. */
data class ServiceImage(val name: String, val tag: String, val digest: String) {
    override fun toString() = "$name:$tag@$digest"
}

/** What the namespace object records about its env. */
data class EnvMeta(
    val namespace: String,
    val owner: String,
    val expiresAt: Instant,
    val services: List<ServiceImage>,
    val schedule: String,
    val recreateMorning: Boolean = false,
    val keepUntil: Instant? = null,
    val slackThread: String? = null,
)

/** Per-env caps (MVP.md §3.3 `defaults.quota`). Quantities in Kubernetes notation. */
data class EnvQuota(
    val cpu: String = "4",
    val memory: String = "8Gi",
    val persistentVolumeClaims: Int = 5,
    val storage: String = "20Gi",
    /** Applied to containers that don't set their own requests/limits, so the quota admits them. */
    val defaultRequestCpu: String = "100m",
    val defaultRequestMemory: String = "128Mi",
    val defaultLimitCpu: String = "500m",
    val defaultLimitMemory: String = "512Mi",
)

/** Builds the namespace of an env and the objects that cap it (backlog C1). Pure; nothing is applied here. */
object NamespaceManifests {
    const val QUOTA_NAME = "tidepool-quota"
    const val LIMIT_RANGE_NAME = "tidepool-limits"

    fun namespace(meta: EnvMeta): Namespace {
        val annotations = linkedMapOf(
            TideLabels.EXPIRES_AT to meta.expiresAt.toString(),
            TideLabels.SERVICES to meta.services.joinToString(", "),
            TideLabels.SCHEDULE to meta.schedule,
            TideLabels.RECREATE_MORNING to meta.recreateMorning.toString(),
        )
        meta.keepUntil?.let { annotations[TideLabels.KEEP_UNTIL] = it.toString() }
        meta.slackThread?.let { annotations[TideLabels.SLACK_THREAD] = it }
        return NamespaceBuilder()
            .withNewMetadata()
            .withName(meta.namespace)
            .withLabels<String, String>(TideLabels.managed + (TideLabels.OWNER to TideLabels.labelValue(meta.owner)))
            .withAnnotations<String, String>(annotations)
            .endMetadata()
            .build()
    }

    fun resourceQuota(namespace: String, quota: EnvQuota): ResourceQuota = ResourceQuotaBuilder()
        .withNewMetadata().withName(QUOTA_NAME).withNamespace(namespace).withLabels<String, String>(TideLabels.managed).endMetadata()
        .withNewSpec()
        .withHard<String, Quantity>(
            mapOf(
                "requests.cpu" to Quantity(quota.cpu),
                "limits.cpu" to Quantity(quota.cpu),
                "requests.memory" to Quantity(quota.memory),
                "limits.memory" to Quantity(quota.memory),
                "persistentvolumeclaims" to Quantity(quota.persistentVolumeClaims.toString()),
                "requests.storage" to Quantity(quota.storage),
            ),
        )
        .endSpec()
        .build()

    fun limitRange(namespace: String, quota: EnvQuota): LimitRange = LimitRangeBuilder()
        .withNewMetadata().withName(LIMIT_RANGE_NAME).withNamespace(namespace).withLabels<String, String>(TideLabels.managed).endMetadata()
        .withNewSpec()
        .addNewLimit()
        .withType("Container")
        .withDefaultRequest<String, Quantity>(mapOf("cpu" to Quantity(quota.defaultRequestCpu), "memory" to Quantity(quota.defaultRequestMemory)))
        .withDefault<String, Quantity>(mapOf("cpu" to Quantity(quota.defaultLimitCpu), "memory" to Quantity(quota.defaultLimitMemory)))
        .endLimit()
        .endSpec()
        .build()
}
