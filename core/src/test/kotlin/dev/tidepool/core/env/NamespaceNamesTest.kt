package dev.tidepool.core.env

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class NamespaceNamesTest {

    @ParameterizedTest
    @ValueSource(strings = ["orders-pr-42", "abc", "smoke-1", "a23456789012345678901234567890", "kube", "awsome"])
    fun `valid names`(name: String) {
        assertNull(NamespaceNames.check(name))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Orders_PR42", "ab", "a234567890123456789012345678901", "1orders", "-orders", "orders-",
            "orders.pr", "orders pr", "", "ORDERS",
        ],
    )
    fun `badly formatted names`(name: String) {
        assertInstanceOf(NameProblem.BadFormat::class.java, NamespaceNames.check(name))
    }

    @Test
    fun `bad format message matches the MVP wording`() {
        assertEquals(
            "\"Orders_PR42\" isn't a valid namespace: use lowercase letters, digits and '-', 3–30 chars, starting with a letter",
            NamespaceNames.check("Orders_PR42")!!.message,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["default", "tidepool", "traefik", "kube-system", "kube-public", "aws-observability", "amazon-cloudwatch", "eks-addons"])
    fun `reserved names`(name: String) {
        assertInstanceOf(NameProblem.Reserved::class.java, NamespaceNames.check(name))
    }

    @ParameterizedTest
    @CsvSource(
        "asha, orders-api, pr-42, asha-orders-pr42",
        "ravi, payments-api, main, ravi-payments-main",
        "asha, web, sha-abc1234, asha-web-shaabc1234",
        "Asha.K, orders-service, 1.4.0, ashak-orders-140",
        "asha, order-history-api, pr-7, asha-order-hist-pr7",
        "kube, orders-api, main, env-kube-orders-main",
        "42bob, web, main, env-42bob-web-main",
        "'', web, main, web-main",
        "'', '', '', env",
        "averyveryverylongusername, averyveryverylongservice, averyveryverylongtagname-123, averyver-averyveryv-averyve",
    )
    fun `auto names`(user: String, service: String, tag: String, expected: String) {
        val name = NamespaceNames.autoName(user, service, tag)
        assertEquals(expected, name)
        assertNull(NamespaceNames.check(name))
        assertTrue(name.length <= NamespaceNames.MAX_LENGTH - 3, "leaves room for a -NN suffix")
    }

    @Test
    fun `first free returns the base when not taken`() {
        assertEquals("orders-pr-42", NamespaceNames.firstFree("orders-pr-42") { false })
    }

    @Test
    fun `first free adds -2, -3 when taken`() {
        val taken = setOf("asha-orders-pr42", "asha-orders-pr42-2")
        assertEquals("asha-orders-pr42-3", NamespaceNames.firstFree("asha-orders-pr42", taken::contains))
    }

    @Test
    fun `suffix shortens a long base to stay within 30 chars`() {
        val base = "a23456789012345678901234567890"
        val name = NamespaceNames.firstFree(base) { it == base }!!
        assertEquals("a234567890123456789012345678-2", name)
        assertNull(NamespaceNames.check(name))
    }

    @Test
    fun `suffix never leaves a double dash`() {
        val base = "a2345678901234567890123456-890"
        val taken = setOf(base) + (2..9).map { "${base.take(28)}-$it" }
        val name = NamespaceNames.firstFree(base, taken::contains)!!
        assertEquals("a2345678901234567890123456-10", name)
        assertNull(NamespaceNames.check(name))
    }

    @Test
    fun `first free gives up after the max suffix`() {
        assertNull(NamespaceNames.firstFree("smoke") { true })
    }

    @Test
    fun `suggestion skips the base itself`() {
        assertEquals("orders-pr-42-2", NamespaceNames.suggestion("orders-pr-42") { false })
    }

    @Test
    fun `first free refuses an invalid base`() {
        assertThrows<IllegalArgumentException> { NamespaceNames.firstFree("Bad_Name") { false } }
    }
}
