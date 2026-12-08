package dev.tidepool.examples.payments

import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import kotlin.system.exitProcess

@SpringBootApplication
class PaymentsApplication

/**
 * `--migrate-only` (tide.yaml `requires.postgres.migrate`): start without the web server or Kafka listeners,
 * let Flyway migrate, and exit.
 */
fun main(args: Array<String>) {
    val app = SpringApplication(PaymentsApplication::class.java)
    if ("--migrate-only" in args) {
        app.setWebApplicationType(WebApplicationType.NONE)
        app.setDefaultProperties(mapOf("spring.kafka.listener.auto-startup" to "false"))
        exitProcess(SpringApplication.exit(app.run(*args)))
    }
    app.run(*args)
}

/** `{"orderId":1,"amount":12.50}` → order id and amount; null when there's no order id. */
fun parseOrderCreated(message: String): Pair<Long, BigDecimal>? {
    val orderId = Regex(""""orderId"\s*:\s*(\d+)""").find(message)?.groupValues?.get(1)?.toLong() ?: return null
    val amount = Regex(""""amount"\s*:\s*([0-9.]+)""").find(message)?.groupValues?.get(1)?.toBigDecimal() ?: BigDecimal.ZERO
    return orderId to amount
}

data class Payment(val orderId: Long, val amount: BigDecimal, val status: String)

data class PaymentRequest(val orderId: Long, val amount: BigDecimal)

@Service
class Payments(private val jdbc: JdbcClient, private val kafka: KafkaTemplate<String, String>) {
    fun find(orderId: Long): Payment? = jdbc.sql("select order_id, amount, status from payments where order_id = ?").param(orderId)
        .query { rs, _ -> Payment(rs.getLong(1), rs.getBigDecimal(2), rs.getString(3)) }.optional().orElse(null)

    /** Records the payment once per order (a redelivered event is a no-op) and announces it on `order-paid`. */
    fun pay(orderId: Long, amount: BigDecimal): Payment {
        try {
            jdbc.sql("insert into payments(order_id, amount, status) values (?, ?, 'PAID')").params(orderId, amount).update()
        } catch (e: DuplicateKeyException) {
            return find(orderId)!!
        }
        kafka.send(ORDER_PAID, orderId.toString(), """{"orderId":$orderId,"amount":$amount}""")
        return Payment(orderId, amount, "PAID")
    }

    /** `order-created` messages are `{"orderId":1,"amount":12.50}`. */
    @KafkaListener(topics = [ORDER_CREATED], groupId = "payments-api")
    fun onOrderCreated(message: String) {
        val (orderId, amount) = parseOrderCreated(message) ?: return
        pay(orderId, amount)
    }

    companion object {
        const val ORDER_CREATED = "order-created"
        const val ORDER_PAID = "order-paid"
    }
}

@RestController
class PaymentController(private val payments: Payments) {
    @GetMapping("/payments/{orderId}")
    fun get(@PathVariable orderId: Long): Payment = payments.find(orderId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    @PostMapping("/payments")
    fun pay(@RequestBody req: PaymentRequest): Payment = payments.pay(req.orderId, req.amount)
}
