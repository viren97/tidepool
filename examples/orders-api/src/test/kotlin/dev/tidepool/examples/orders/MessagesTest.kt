package dev.tidepool.examples.orders

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class MessagesTest {
    @Test
    fun `order-created carries what payments-api reads, order-paid gives the id back`() {
        val text = orderCreated(Order(42, "Blue mug", BigDecimal("12.50"), "CREATED"))
        assertEquals("""{"orderId":42,"amount":12.50}""", text)
        assertEquals(42L, orderIdOf("""{"orderId":42,"amount":12.50}"""))
        assertEquals(null, orderIdOf("nope"))
    }
}
