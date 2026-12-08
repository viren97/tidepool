package dev.tidepool.server.web

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.security.authentication.BadCredentialsException
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken

class AuthRulesTest {
    @Test
    fun `handles come from the email's local part`() {
        assertEquals("asha", TidepoolUser.handleFromEmail("asha@acme.com"))
        assertEquals("asha-k", TidepoolUser.handleFromEmail("Asha.K@acme.com"))
    }

    @Test
    fun `allowed email domains`() {
        assertTrue(AllowedDomainsUserService.allowed("asha@acme.com", listOf("acme.com")))
        assertFalse(AllowedDomainsUserService.allowed("asha@evil-acme.com", listOf("acme.com")))
        assertFalse(AllowedDomainsUserService.allowed(null, listOf("acme.com")))
        assertTrue(AllowedDomainsUserService.allowed("anyone@else.org", emptyList()))
    }

    @Test
    fun `dev login takes any lowercase name`() {
        val ok = DevLoginProvider().authenticate(UsernamePasswordAuthenticationToken.unauthenticated("asha", "dev"))
        assertEquals("asha", ok.name)
        assertTrue(ok.isAuthenticated)
        assertThrows<BadCredentialsException> { DevLoginProvider().authenticate(UsernamePasswordAuthenticationToken.unauthenticated("Asha!", "dev")) }
    }
}
