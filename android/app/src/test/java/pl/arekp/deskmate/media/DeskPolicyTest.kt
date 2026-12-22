package pl.arekp.deskmate.media

import org.junit.Assert.*
import org.junit.Test

class DeskPolicyTest {
    private val url = "https://radio.example:8443/live?format=mp3"

    @Test fun acceptsOnlyDirectHttpsAddresses() {
        assertTrue(stationUrl(url))
        listOf("http://radio.example", "https:///x", "https://user:pass@radio.example",
            "content://audio/1", "https://radio.example:99999", "https://bad host/live")
            .forEach { assertFalse(it, stationUrl(it)) }
    }

    @Test fun dockingNeverOverridesPrivacyOrMissingConsent() {
        assertEquals(Launch.NONE, deskLaunch(true, true, true, true, true))
        assertEquals(Launch.NONE, deskLaunch(false, false, true, true, true))
        assertEquals(Launch.NOTIFY, deskLaunch(true, false, false, false, true))
        assertEquals(Launch.NOTIFY, deskLaunch(true, false, true, false, false))
        assertEquals(Launch.START, deskLaunch(true, false, true, false, true))
        assertEquals(Launch.FACE, deskLaunch(true, false, true, true, false))
    }

    @Test fun conversationRestoresCurrentLevelButCannotRearmStoppedStation() {
        val policy = PlaybackPolicy()
        policy.talking = true
        policy.percent = 80
        assertEquals(0.12f, policy.volume, 0.001f)
        policy.talking = false
        assertEquals(0.8f, policy.volume, 0.001f)
        assertNull(policy.resume(null, listOf(url), true, true))
    }

    @Test fun resumeRequiresSavedStationConsentAndAccess() {
        val policy = PlaybackPolicy()
        assertEquals(url, policy.resume(url, listOf(url), true, true))
        assertNull(policy.resume(url, emptyList(), true, true))
        assertNull(policy.resume(url, listOf(url), false, true))
        assertNull(policy.resume(url, listOf(url), true, false))
        val insecure = "http://radio.example"
        assertNull(policy.resume(insecure, listOf(insecure), true, true))
    }
}
