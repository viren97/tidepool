package dev.tidepool.examples.payments

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class OrderCreatedParsingTest {
    @Test
    fun `reads order id and amount, ignores junk`() {
        assertEquals(42L to BigDecimal("12.50"), parseOrderCreated("""{"orderId": 42, "amount": 12.50}"""))
        assertEquals(7L to BigDecimal.ZERO, parseOrderCreated("""{"orderId":7}"""))
        assertEquals(null, parseOrderCreated("not json"))
    }
}
