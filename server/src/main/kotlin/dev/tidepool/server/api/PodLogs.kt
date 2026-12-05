package dev.tidepool.server.api

import dev.tidepool.server.deployer.Manifests
import dev.tidepool.server.envs.EnvRequestException
import io.fabric8.kubernetes.client.KubernetesClient
import java.io.OutputStream

/** A service's logs in an env (`GET /api/v1/envs/{ns}/logs/{svc}`, MVP.md §8; backlog E6b). */
interface PodLogs {
    fun tail(namespace: String, service: String, lines: Int): String

    /** Writes the last [lines] lines, then new ones as they come, until the client goes away. */
    fun follow(namespace: String, service: String, lines: Int, out: OutputStream)
}

/** Reads the newest pod of the service's Deployment (selected by its component label). */
class Fabric8PodLogs(private val client: KubernetesClient) : PodLogs {
    override fun tail(namespace: String, service: String, lines: Int): String =
        pod(namespace, service).tailingLines(lines).log

    override fun follow(namespace: String, service: String, lines: Int, out: OutputStream) {
        pod(namespace, service).tailingLines(lines).watchLog().use { watch ->
            // Ends when the pod's stream ends, or when writing fails because the client went away.
            val buf = ByteArray(8192)
            val input = watch.output
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                out.flush()
            }
        }
    }

    private fun pod(namespace: String, service: String) = client.pods().inNamespace(namespace)
        .withLabels(Manifests.selector(service)).list().items
        .maxByOrNull { it.metadata.creationTimestamp ?: "" }
        ?.let { client.pods().inNamespace(namespace).withName(it.metadata.name) }
        ?: throw EnvRequestException(EnvRequestException.Kind.NOT_FOUND, "No running pod for $service in $namespace")
}
