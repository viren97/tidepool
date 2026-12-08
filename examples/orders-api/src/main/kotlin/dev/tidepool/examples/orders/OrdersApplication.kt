package dev.tidepool.examples.orders

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.RestClient
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.config.annotation.CorsRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.math.BigDecimal
import java.time.Duration
import kotlin.system.exitProcess

@SpringBootApplication
class OrdersApplication

/** `--migrate-only`: Flyway migrates, then the process exits (tide.yaml `requires.postgres.migrate`). */
fun main(args: Array<String>) {
    val app = SpringApplication(OrdersApplication::class.java)
    if ("--migrate-only" in args) {
        app.setWebApplicationType(WebApplicationType.NONE)
        app.setDefaultProperties(mapOf("spring.kafka.listener.auto-startup" to "false"))
        exitProcess(SpringApplication.exit(app.run(*args)))
    }
    app.run(*args)
}

data class Order(val id: Long, val item: String, val amount: BigDecimal, val status: String)

data class NewOrder(val item: String, val amount: BigDecimal)

/** `GET /orders/{id}`: the order plus what payments-api knows about it (null when it doesn't answer). */
data class OrderDetail(val order: Order, val payment: Map<String, Any?>?)

@Service
class Orders(
    private val jdbc: JdbcClient,
    private val redis: StringRedisTemplate,
    private val kafka: KafkaTemplate<String, String>,
    private val json: JsonMapper,
) {
    private val mapper = { rs: java.sql.ResultSet, _: Int -> Order(rs.getLong("id"), rs.getString("item"), rs.getBigDecimal("amount"), rs.getString("status")) }

    /** Newest first, cached in Redis for 30 s; any change clears the cache. */
    fun list(): List<Order> {
        runCatching { redis.opsForValue().get(CACHE) }.getOrNull()?.let { return json.readValue(it) }
        val orders = jdbc.sql("select * from orders order by id desc limit 100").query(mapper).list()
        runCatching { redis.opsForValue().set(CACHE, json.writeValueAsString(orders), Duration.ofSeconds(30)) }
        return orders
    }

    fun find(id: Long): Order? = jdbc.sql("select * from orders where id = ?").param(id).query(mapper).optional().orElse(null)

    fun create(new: NewOrder): Order {
        require(new.item.isNotBlank() && new.amount > BigDecimal.ZERO) { "item and a positive amount are required" }
        val keys = GeneratedKeyHolder()
        jdbc.sql("insert into orders(item, amount, status) values (?, ?, 'CREATED')").params(new.item, new.amount).update(keys, "id")
        val order = Order(keys.key!!.toLong(), new.item, new.amount, "CREATED")
        evict()
        kafka.send(ORDER_CREATED, order.id.toString(), orderCreated(order))
        return order
    }

    @KafkaListener(topics = [ORDER_PAID], groupId = "orders-api")
    fun onOrderPaid(message: String) {
        val id = orderIdOf(message) ?: return
        jdbc.sql("update orders set status = 'PAID' where id = ?").param(id).update()
        evict()
    }

    private fun evict() { runCatching { redis.delete(CACHE) } }

    companion object {
        const val CACHE = "orders:all"
        const val ORDER_CREATED = "order-created"
        const val ORDER_PAID = "order-paid"
    }
}

/** The `order-created` message payments-api reads. */
fun orderCreated(order: Order) = """{"orderId":${order.id},"amount":${order.amount}}"""

fun orderIdOf(message: String): Long? = Regex(""""orderId"\s*:\s*(\d+)""").find(message)?.groupValues?.get(1)?.toLong()

@RestController
class OrderController(private val orders: Orders, @Value("\${payments.url}") paymentsUrl: String) {
    private val payments = RestClient.builder().baseUrl(paymentsUrl).build()

    @GetMapping("/healthz")
    fun health() = "ok"

    @GetMapping("/orders")
    fun list() = orders.list()

    @GetMapping("/orders/{id}")
    fun get(@PathVariable id: Long): OrderDetail {
        val order = orders.find(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val payment = runCatching { payments.get().uri("/payments/{id}", id).retrieve().body(Map::class.java) }.getOrNull()
        @Suppress("UNCHECKED_CAST")
        return OrderDetail(order, payment as Map<String, Any?>?)
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestBody new: NewOrder): Order = try {
        orders.create(new)
    } catch (e: IllegalArgumentException) {
        throw ResponseStatusException(HttpStatus.BAD_REQUEST, e.message)
    }
}

/** The web frontend calls this API from another host (`web-<ns>…` → `orders-api-<ns>…`). */
@Configuration
class Cors : WebMvcConfigurer {
    override fun addCorsMappings(registry: CorsRegistry) {
        registry.addMapping("/orders/**").allowedMethods("GET", "POST")
        registry.addMapping("/orders").allowedMethods("GET", "POST")
    }
}
