package com.androidharness.app.tools

import java.net.InetAddress
import okhttp3.Dns

/**
 * Fake resolver for network-tool tests: every host "resolves" to one public
 * address, so fake hosts (uuid .com pages behind an interceptor transport)
 * pass the production public-address validation/pinning without real DNS.
 * The validation itself still runs — a fake returning a private address
 * would be rejected exactly like a rebinding answer.
 */
internal val fakePublicDns: Dns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        listOf(InetAddress.getByName("93.184.216.34"))
}
