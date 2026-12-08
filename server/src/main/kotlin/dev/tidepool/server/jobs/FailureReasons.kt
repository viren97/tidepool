package dev.tidepool.server.jobs

import io.fabric8.kubernetes.client.KubernetesClientException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Duration

/**
 * Failure text people can act on (backlog J1a): what failed in plain words, not an exception class or a wrapped
 * chain. The text is stored on the step and job and shown in Slack and the UI.
 */
object FailureReasons {
    fun readable(e: Throwable): String {
        if (e is PermanentJobFailure || e is StepTimeout) return e.message!!
        val chain = generateSequence(e) { it.cause.takeIf { c -> c !== it } }.toList()
        chain.firstNotNullOfOrNull { it as? KubernetesClientException }?.let { k ->
            val status = k.status?.message?.takeIf { it.isNotBlank() }
            return when (k.code) {
                401, 403 -> "Kubernetes refused the request (${k.code}): ${status ?: "check Tidepool's cluster permissions"}"
                404 -> "Kubernetes: not found${status?.let { ": $it" } ?: ""}"
                409 -> "Kubernetes: conflict${status?.let { ": $it" } ?: ""}"
                0, -1 -> "Can't reach the Kubernetes API: ${root(chain).message ?: k.message}"
                else -> "Kubernetes error ${k.code}: ${status ?: k.message}"
            }
        }
        val root = root(chain)
        return when (root) {
            is UnknownHostException -> "Can't resolve ${root.message}: DNS or network problem"
            is ConnectException -> "Connection refused: ${root.message ?: "the service isn't listening"}"
            is SocketTimeoutException -> "Network timeout: ${root.message ?: "no answer in time"}"
            is IOException -> "Network error: ${root.message ?: root.javaClass.simpleName}"
            else -> (e.message ?: root.message)?.takeIf { it.isNotBlank() } ?: "${root.javaClass.simpleName} (no message)"
        }
    }

    fun duration(d: Duration): String = when {
        d.toMinutes() >= 60 && d.toMinutesPart() == 0 -> "${d.toHours()}h"
        d.toSeconds() >= 60 && d.toSecondsPart() == 0 -> "${d.toMinutes()} min"
        else -> "${d.toSeconds()}s"
    }

    private fun root(chain: List<Throwable>) = chain.last()
}
