package dev.tidepool.server.jobs

import io.fabric8.kubernetes.api.model.StatusBuilder
import io.fabric8.kubernetes.client.KubernetesClientException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.UnknownHostException
import java.time.Duration

class FailureReasonsTest {
    @Test
    fun `kubernetes errors say what kubernetes said`() {
        val forbidden = KubernetesClientException(StatusBuilder().withCode(403).withMessage("namespaces is forbidden: User cannot create").build())
        assertEquals("Kubernetes refused the request (403): namespaces is forbidden: User cannot create", FailureReasons.readable(RuntimeException("wrapped", forbidden)))
        val down = KubernetesClientException("Operation: [create] failed", ConnectException("Connection refused"))
        assertEquals("Can't reach the Kubernetes API: Connection refused", FailureReasons.readable(down))
    }

    @Test
    fun `network errors and plain messages`() {
        assertEquals("Can't resolve api.github.com: DNS or network problem", FailureReasons.readable(IllegalStateException("x", UnknownHostException("api.github.com"))))
        assertEquals("Connection refused: payments-api", FailureReasons.readable(ConnectException("payments-api")))
        assertEquals("no image for web:main", FailureReasons.readable(IllegalStateException("no image for web:main")))
        assertEquals("NullPointerException (no message)", FailureReasons.readable(NullPointerException()))
        assertEquals("step 'deploy' took longer than 30 min", FailureReasons.readable(StepTimeout("deploy", Duration.ofMinutes(30))))
        assertEquals("2h", FailureReasons.duration(Duration.ofHours(2)))
    }
}
