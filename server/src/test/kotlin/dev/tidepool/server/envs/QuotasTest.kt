package dev.tidepool.server.envs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class QuotasTest {
    @Test
    fun `per-user limit names the envs, as in the error table`() {
        assertEquals(
            "You have 3 envs (max 3): orders-pr-12, asha-web-main, qa-7. Delete one with /tide down <ns>",
            Quotas.refusal(listOf("orders-pr-12", "asha-web-main", "qa-7"), total = 10, perUser = 3, overall = 30),
        )
    }

    @Test
    fun `cluster-wide limit`() {
        assertEquals(
            "Tidepool is at its limit of 30 envs. Try again when one is deleted, or ask an admin to raise maxEnvs",
            Quotas.refusal(listOf("qa-7"), total = 30, perUser = 3, overall = 30),
        )
    }

    @Test
    fun `under both limits`() {
        assertNull(Quotas.refusal(listOf("qa-7", "qa-8"), total = 29, perUser = 3, overall = 30))
    }
}
