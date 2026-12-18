package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Test

class InternetRoutesTest {
    @Test fun handoffNeedsAnAuthenticatedLinkAndTwoDifferentKnownNetworks() {
        assertEquals(false, lostOnHandoff(false, 10, 11))
        assertEquals(false, lostOnHandoff(true, 10, 10))
        assertEquals(false, lostOnHandoff(true, 10, 0))
        assertEquals(true, lostOnHandoff(true, 10, 11))
    }

    @Test fun waitOnlyForAnEmptyEarlyIceDescription() {
        val empty = "v=0\r\na=end-of-candidates\r\n"
        assertEquals(true, InternetRoutes.waitForNetwork(empty, false))
        assertEquals(false, InternetRoutes.waitForNetwork(empty, true))
        assertEquals(false, InternetRoutes.waitForNetwork(
            "v=0\r\na=candidate:1 1 udp 100 192.0.2.1 5000 typ host\r\n", false))
    }

    @Test fun onlyPreferVpnAfterFailureWhenAvailableToThisApp() {
        assertEquals(false, InternetRoutes.preferVpn(false, false))
        assertEquals(false, InternetRoutes.preferVpn(false, true))
        assertEquals(false, InternetRoutes.preferVpn(true, false))
        assertEquals(true, InternetRoutes.preferVpn(true, true))
    }
    @Test fun relayIsScopedToCurrentRoomAndNetworkAndExpires() {
        val hints = RelayHints()
        hints.remember("A", 10, 0, "failed")
        assertEquals(true, hints.prefer("A", 10, 1000))
        assertEquals(false, hints.prefer("B", 10, 1000))
        assertEquals(false, hints.prefer("A", 20, 1000))
        assertEquals(false, hints.prefer("A", 10, 120000))
        hints.remember("A", 10, 200000, "turn")
        assertEquals(true, hints.prefer("A", 10, 799999))
        assertEquals(false, hints.prefer("A", 10, 800000))
        hints.remember("A", 10, 810000, "failed")
        hints.remember("A", 10, 812000, "direct")
        assertEquals(false, hints.prefer("A", 10, 813000))
    }

    @Test fun startOnIndependentHostAndKeepOneCooldownPerAliasGroup() {
        val routes = InternetRoutes
        val now = 5_000_000L
        assertEquals(0, routes.preferred(now))
        assertEquals("signal.nian.trade", routes.host(0))
        val alias = routes.host(1)
        try {
            routes.opened(0, 130, now)
            routes.opened(1, 50, now)
            routes.opened(2, 95, now)
            assertEquals(1, routes.preferred(now))
            routes.blockedUntil[1] = now + 60_000
            routes.rotate(1,alias)
            routes.rotate(1,alias)
            assertEquals("ezcall-connect.ehsatnb.workers.dev", routes.host(1))
            assertEquals(2, routes.preferred(now))
            assertEquals(1, routes.preferred(now + 60_000))
            assertEquals(0, routes.preferred(now + 300_000))
        } finally {
            routes.blockedUntil.fill(0)
            routes.rotate(1, routes.host(1))
        }
    }
}
