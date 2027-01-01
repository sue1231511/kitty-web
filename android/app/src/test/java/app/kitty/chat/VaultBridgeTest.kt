package app.kitty.chat

import android.webkit.JavascriptInterface
import org.junit.Assert.*
import org.junit.Test

class VaultBridgeTest {
    @Test fun vaultUrlUsesConfiguredBaseWithoutAuthParameters() {
        val page = VaultPage("https://vault.example.org/kit/")
        assertEquals("https://vault.example.org/kit/vault.html", page.url)
        assertTrue(page.allows("https://VAULT.example.org:443/kit/vault.html", true))
        assertTrue(page.allows("https://vault.example.org/api/mcp", false))
        assertFalse(page.allows("https://vault.example.org/api/mcp", true))
        assertFalse(page.allows(page.url + "?token=ignored", true))
        assertFalse(page.allows(page.url + "#other", true))
        for (address in listOf("https://user@vault.example.org", "https://vault.example.org/?t=x", "http://vault.example.org")) {
            assertThrows(IllegalArgumentException::class.java) { VaultPage(address) }
        }
    }

    @Test fun otherOriginsAndLocalSchemesAreNeverTrusted() {
        val page = VaultPage("https://vault.example.org:8443")
        assertTrue(page.allows(page.url, true))
        for (other in listOf("https://vault.example.org", "https://vault.example.org.evil.invalid:8443",
            "https://vault.example.org:8443@other.invalid", "https://user@vault.example.org:8443",
            "http://vault.example.org:8443", "content://vault.example.org:8443", "file:///tmp", "data:text/html,hi", "bad url")) {
            assertFalse(page.allows("$other/vault.html", true))
            assertFalse(page.allows("$other/style.css", false))
        }
    }

    @Test fun densityAndCapUseFullDisplayHeight() {
        assertEquals(523, vaultHeight(190.0, 2.75f, 2160))
        assertEquals(1836, vaultHeight(9999.0, 2.75f, 2160))
        for (bad in listOf(-1.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY)) assertNull(vaultHeight(bad, 3f, 2160))
        assertEquals(1500L, VAULT_TIMEOUT_MS)
        assertEquals(150, VAULT_RESIZE_MS)
        assertEquals(160, VAULT_FADE_MS)
    }

    @Test fun onlySixJavascriptMethodsAreExported() {
        val methods = VaultBridge::class.java.declaredMethods.filter { it.isAnnotationPresent(JavascriptInterface::class.java) }
        assertEquals(setOf("getTheme", "getToken", "onHeight", "onReady", "close", "onAuthExpired"), methods.map { it.name }.toSet())
    }

    @Test fun callbacksAreQueuedAndStaleRequestsCannotSignOutAnotherSession() {
        val queue = mutableListOf<() -> Unit>()
        val seen = mutableListOf<String>()
        fun bridge() = VaultBridge("fixture", false, { queue.add(it) }, { seen.add("height=$it") },
            { seen.add("ready") }, { seen.add("close") }, { seen.add("expired") })
        val first = bridge()
        assertEquals("fixture", first.getToken()); assertEquals("light", first.getTheme())
        first.changeTheme(true); assertEquals("dark", first.getTheme())
        first.onReady(); first.onHeight(-1.0); first.onHeight(189.5); first.onAuthExpired(); first.close()
        assertTrue(seen.isEmpty()); queue.forEach { it() }; queue.clear()
        assertEquals(listOf("ready", "height=189.5", "expired"), seen); assertEquals("", first.getToken())
        val old = bridge(); old.onAuthExpired(); old.dispose(); old.onReady(); queue.forEach { it() }
        assertEquals(3, seen.size); assertEquals("", old.getToken())
    }

    @Test fun closeIsIdempotentAndRevokesBridge() {
        var closed = 0
        val bridge = VaultBridge("test", true, { it() }, {}, {}, { closed++ }, { fail("already closed") })
        bridge.close(); bridge.close(); bridge.onAuthExpired()
        assertEquals(1, closed); assertEquals("", bridge.getToken())
    }
}
