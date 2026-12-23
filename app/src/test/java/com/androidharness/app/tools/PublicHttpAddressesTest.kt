package com.androidharness.app.tools

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicHttpAddressesTest {
    @Test
    fun `local private and transition addresses are blocked`() {
        for (ip in listOf("127.0.0.1", "127.1.2.3", "0.0.0.0", "10.0.0.1", "172.16.0.1",
            "192.168.1.1", "169.254.169.254", "100.64.0.1", "198.18.0.1", "224.0.0.1",
            "::1", "::", "fc00::1", "fe80::1", "::ffff:127.0.0.1", "64:ff9b::7f00:1",
            "2002:7f00:1::", "2001:db8::1")) {
            assertFalse(ip, PublicHttpAddresses.isPublic(InetAddress.getByName(ip)))
        }
    }

    @Test
    fun `public IPv4 and IPv6 addresses are allowed`() {
        for (ip in listOf("8.8.8.8", "1.1.1.1", "2606:4700:4700::1111")) {
            assertTrue(ip, PublicHttpAddresses.isPublic(InetAddress.getByName(ip)))
        }
    }

    @Test(expected = java.io.IOException::class)
    fun `mixed public private DNS answers are rejected`() {
        PublicHttpAddresses.validate(listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("127.0.0.1")))
    }

    @Test
    fun `injected resolver answers are validated and pinned`() {
        val public = InetAddress.getByName("93.184.216.34")
        val resolver = object : okhttp3.Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "rebinding.example.com" -> listOf(InetAddress.getByName("192.168.1.1"))
                else -> listOf(public)
            }
        }
        // Fake public answer passes validation through the seam.
        org.junit.Assert.assertEquals(listOf(public),
            PublicHttpAddresses.resolvePublic(resolver, "page.example.com"))
        // A private answer through the same seam is still rejected.
        try {
            PublicHttpAddresses.resolvePublic(resolver, "rebinding.example.com")
            org.junit.Assert.fail("private resolver answer must be rejected")
        } catch (expected: java.io.IOException) {
            // expected
        }
        // Pinned host answers from the validated set without re-resolving;
        // other hosts (redirect hops) resolve + validate through the seam.
        val pinned = PublicHttpAddresses.pinnedDns(resolver, "page.example.com", listOf(public))
        org.junit.Assert.assertEquals(listOf(public), pinned.lookup("page.example.com"))
        org.junit.Assert.assertEquals(listOf(public), pinned.lookup("cdn.example.com"))
        try {
            pinned.lookup("rebinding.example.com")
            org.junit.Assert.fail("redirect to a private answer must be rejected")
        } catch (expected: java.io.IOException) {
            // expected
        }
    }
}
