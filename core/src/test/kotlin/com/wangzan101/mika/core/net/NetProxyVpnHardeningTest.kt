package com.wangzan101.mika.core.net

import okhttp3.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class NetProxyVpnHardeningTest {
    @Test fun preferIpv4OrdersV4AheadOfV6AndPreservesFallback() {
        val v6 = InetAddress.getByName("2408:8444:582:ce22::1")
        val v4 = InetAddress.getByName("1.2.3.4")
        val ordered = NetProxy.preferIpv4(listOf(v6, v4))
        assertEquals(2, ordered.size)
        assertTrue(ordered[0] is Inet4Address)
        assertEquals(v4, ordered[0])
        assertEquals(v6, ordered[1])
    }

    @Test fun preferIpv4KeepsV6OnlyListsIntact() {
        val v6a = InetAddress.getByName("2408:8444:582:ce22::1")
        val v6b = InetAddress.getByName("2408:8444:582:ce22::2")
        val ordered = NetProxy.preferIpv4(listOf(v6a, v6b))
        assertEquals(listOf(v6a, v6b), ordered)
    }

    @Test fun clientConfiguresVpnResilientPoolingAndConcurrency() {
        val proxy = NetProxy { "" }
        val client = proxy.client()
        assertEquals(listOf(Protocol.HTTP_1_1), client.protocols)
        assertTrue(client.retryOnConnectionFailure)
        assertTrue("maxRequestsPerHost should support concurrent sessions", client.dispatcher.maxRequestsPerHost >= 16)
        assertTrue("connectTimeout should tolerate VPN handshake", client.connectTimeoutMillis >= 20_000)
        // evictConnections must be safe to call repeatedly on network/VPN switches
        proxy.evictConnections()
    }
}
