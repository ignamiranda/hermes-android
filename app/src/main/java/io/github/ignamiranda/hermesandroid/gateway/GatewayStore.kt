package io.github.ignamiranda.hermesandroid.gateway

/**
 * The smallest storage seam the gateway needs: read, write and remove one string under one key.
 *
 * Kept as an interface so the single-URL rules in [GatewayStore] are ordinary JVM tests over
 * [InMemoryKeyValueStore]; `GatewayPrefs` supplies the SharedPreferences implementation on device.
 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

/** A [KeyValueStore] over a plain map, for tests and for any caller that wants no persistence. */
class InMemoryKeyValueStore(initial: Map<String, String> = emptyMap()) : KeyValueStore {

    private val values = LinkedHashMap<String, String>(initial)

    override fun getString(key: String): String? = values[key]

    override fun putString(key: String, value: String) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }

    /** Every stored pair, for tests asserting that nothing extra is written. */
    fun snapshot(): Map<String, String> = values.toMap()
}

/**
 * Persists exactly one thing: the normalised home gateway URL, under [KEY_HOME_GATEWAY_URL].
 *
 * No credentials, no machine list, no second address. Saving replaces the previous value rather
 * than adding to it, and [read] never invents a default. A value that no longer parses (an older
 * format, a hand-edited preference) reads as absent so setup asks again instead of the app
 * launching into a broken gateway; [readRaw] still exposes the text for diagnosis.
 *
 * Pure Kotlin: the Android implementation of [KeyValueStore] lives in `GatewayPrefs`.
 */
class GatewayStore(private val storage: KeyValueStore) {

    /** The saved gateway, or null when none is saved or the saved text no longer parses. */
    fun read(): GatewayUrl? {
        val raw = readRaw() ?: return null
        return (GatewayUrl.parse(raw) as? GatewayUrlResult.Valid)?.url
    }

    /** The stored text exactly as written, or null. */
    fun readRaw(): String? = storage.getString(KEY_HOME_GATEWAY_URL)

    /** True when a readable gateway is saved. */
    fun hasGateway(): Boolean = read() != null

    /** Writes the one URL, replacing any previous one. */
    fun save(url: GatewayUrl) {
        storage.putString(KEY_HOME_GATEWAY_URL, url.baseUrl)
    }

    /** Removes the saved URL; the next launch starts at setup again. */
    fun clear() {
        storage.remove(KEY_HOME_GATEWAY_URL)
    }

    companion object {
        /**
         * The one preference key the shell writes. Later tickets (proxy, sign-in) read the home
         * gateway through this store rather than parsing SharedPreferences themselves.
         */
        const val KEY_HOME_GATEWAY_URL = "home_gateway_url"
    }
}
