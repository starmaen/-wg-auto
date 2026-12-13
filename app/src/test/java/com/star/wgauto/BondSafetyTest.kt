package com.star.wgauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BondSafetyTest {
    @Test fun secureUrlNormalizesHttpsAndHostname() {
        assertEquals("wss://example.com/m", secureRelayUrl(" https://example.com/ "))
        assertEquals("wss://example.com/m", secureRelayUrl("example.com"))
        assertEquals("wss://example.com/custom", secureRelayUrl("WSS://example.com/custom"))
    }

    @Test fun insecureOrMalformedUrlsAreRejected() {
        for (s in listOf("http://example.com", "ws://example.com", "https://", "wss://u:p@example.com", "wss://example.com/path?token=x", "wss://example.com/#x", "wss://example.com:0")) {
            assertEquals(s, "", secureRelayUrl(s))
        }
    }

    private fun line(src: String = "192.0.2.8", dst: String = "203.0.113.7", sport: Int = 45555,
                     dport: Int = 443, reverseSport: Int = 7330, state: String = "ESTABLISHED") =
        "ipv4 2 tcp 6 431999 $state src=$src dst=$dst sport=$sport dport=$dport src=127.0.0.1 dst=$src sport=$reverseSport dport=$sport [ASSURED]"

    @Test fun acceptsExactUniqueConntrackTuple() {
        assertEquals("203.0.113.7" to 443, resolveConntrack(line(), "192.0.2.8", 45555, 7330))
    }

    @Test fun doesNotGuessFromPortOrWrongReply() {
        assertNull(resolveConntrack(line(), "192.0.2.9", 45555, 7330))
        assertNull(resolveConntrack(line(reverseSport = 80), "192.0.2.8", 45555, 7330))
        assertNull(resolveConntrack(line(), "192.0.2.8", 45556, 7330))
    }

    @Test fun rejectsAmbiguousAndClosedEntries() {
        assertNull(resolveConntrack(line() + "\n" + line(dst = "203.0.113.9"), "192.0.2.8", 45555, 7330))
        assertNull(resolveConntrack(line(state = "TIME_WAIT"), "192.0.2.8", 45555, 7330))
        assertNull(resolveConntrack(line(dst = "127.0.0.1"), "192.0.2.8", 45555, 7330))
    }
}
