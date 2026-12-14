package org.hermesmobile.app

import org.hermesmobile.app.ui.messengerTailnetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerPrivateRouteTest {
    @Test fun onlyOffersRecoveryForAnActualPrivateDnsName() {
        assertTrue(messengerTailnetAddress("https://node.tailnet.ts.net/"))
        assertTrue(messengerTailnetAddress("HTTPS://NODE.tailnet.ts.net.:9443/api"))
        for (url in listOf("", "https://ts.net", "https://single.ts.net", "http://a.b.ts.net",
            "https://bad.example/a.b.ts.net", "https://u@a.b.ts.net", "https://a.b.ts.net@evil.invalid",
            "https://a.b.ts.net.example", "https://a.b.ts.net?query", "https://a.b.ts.net/#fragment",
            "https://a..b.ts.net", "https://x y.z.ts.net", "https://localhost", "https://example.invalid"))
            assertFalse(url, messengerTailnetAddress(url))
    }
}
