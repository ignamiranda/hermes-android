package io.github.ignamiranda.hermesandroid.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The store's contract: exactly one home gateway, replaced rather than accumulated, visible to a
 * second store over the same storage (a relaunch), cleared on request, and nothing else written.
 */
class GatewayStoreTest {

    private val backing = InMemoryKeyValueStore()
    private val store = GatewayStore(backing)

    private fun gateway(raw: String): GatewayUrl =
        (GatewayUrl.parse(raw) as GatewayUrlResult.Valid).url

    @Test
    fun `nothing is saved on a fresh store`() {
        assertNull(store.read())
        assertNull(store.readRaw())
        assertFalse(store.hasGateway())
    }

    @Test
    fun `a saved gateway reads back normalised`() {
        store.save(gateway("http://192.168.1.10:8080/"))
        assertEquals("http://192.168.1.10:8080", store.read()?.baseUrl)
        assertTrue(store.hasGateway())
    }

    @Test
    fun `saving a second gateway replaces the first, it does not add one`() {
        store.save(gateway("http://old.local:8080"))
        store.save(gateway("https://new.local"))

        assertEquals("https://new.local", store.read()?.baseUrl)
        assertEquals(mapOf(GatewayStore.KEY_HOME_GATEWAY_URL to "https://new.local"), backing.snapshot())
    }

    @Test
    fun `one key is written and it is the documented key`() {
        store.save(gateway("http://hermes.local"))
        assertEquals(setOf("home_gateway_url"), backing.snapshot().keys)
    }

    @Test
    fun `a new store over the same storage sees the saved gateway`() {
        store.save(gateway("http://hermes.local:8080/hermes"))
        val afterRelaunch = GatewayStore(backing)
        assertEquals("http://hermes.local:8080/hermes", afterRelaunch.read()?.baseUrl)
    }

    @Test
    fun `clear removes the saved gateway`() {
        store.save(gateway("http://hermes.local"))
        store.clear()
        assertNull(store.read())
        assertTrue(backing.snapshot().isEmpty())
    }

    @Test
    fun `unparseable stored text reads as absent but stays visible raw`() {
        backing.putString(GatewayStore.KEY_HOME_GATEWAY_URL, "ftp://stale.local")
        assertNull(store.read())
        assertFalse(store.hasGateway())
        assertEquals("ftp://stale.local", store.readRaw())
    }

    @Test
    fun `the launcher destination follows what is saved`() {
        assertEquals(StartDestination.GATEWAY_SETUP, startDestination(store))
        store.save(gateway("http://hermes.local"))
        assertEquals(StartDestination.MAIN, startDestination(store))
        store.clear()
        assertEquals(StartDestination.GATEWAY_SETUP, startDestination(store))
    }
}
