package io.modularmonolith.common.web

import java.net.InetAddress

/**
 * The proxies whose `X-Forwarded-For` is believed: loopback and the networks in `ForwardedHeaders__TrustedProxies`
 * (comma-separated IP addresses and CIDR ranges).
 */
class TrustedProxies private constructor(private val networks: List<Network>) {
    private class Network(private val address: ByteArray, private val prefix: Int) {
        operator fun contains(candidate: ByteArray): Boolean = candidate.size == address.size &&
            (0 until prefix).all { bit -> candidate.bit(bit) == address.bit(bit) }

        private fun ByteArray.bit(index: Int): Int = (this[index / 8].toInt() shr (7 - index % 8)) and 1
    }

    /**
     * The address to limit by: the last hop of the forwarded chain that is not a trusted proxy. The entries before it
     * are whatever the client sent, so they are never used.
     */
    fun clientIp(peer: String, forwardedFor: String?): String {
        var client = parseAddress(peer) ?: return peer
        val hops = forwardedFor.orEmpty().split(',').asReversed().iterator()
        while (isTrusted(client) && hops.hasNext()) {
            client = parseAddress(hops.next()) ?: break
        }
        return InetAddress.getByAddress(client).hostAddress
    }

    private fun isTrusted(address: ByteArray) = networks.any { address in it }

    companion object {
        private val LOOPBACK = listOf("127.0.0.0/8", "::1").map(::parseNetwork)

        fun parse(setting: String): TrustedProxies =
            TrustedProxies(LOOPBACK + setting.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map(::parseNetwork))

        private fun parseNetwork(entry: String): Network {
            val address = parseAddress(entry.substringBefore('/'))
            val bits = (address?.size ?: 0) * 8
            val prefix = if ('/' in entry) entry.substringAfter('/').trim().toIntOrNull() else bits
            check(address != null && prefix != null && prefix in 0..bits) {
                "ForwardedHeaders:TrustedProxies entry '$entry' is not an IP address or CIDR range."
            }
            return Network(address, prefix)
        }

        /** An IPv4 address that is mapped to IPv6 (`::ffff:10.0.0.1`) counts as the IPv4 address. */
        private fun parseAddress(literal: String): ByteArray? = try {
            // Java already returns a mapped address as IPv4. A host name is refused, never looked up.
            InetAddress.ofLiteral(literal.trim()).address
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
