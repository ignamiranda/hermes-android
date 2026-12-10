package io.github.ignamiranda.hermesandroid.gateway

import android.content.Context
import android.content.SharedPreferences

/**
 * Android glue for [GatewayStore]: the one SharedPreferences file the shell writes.
 *
 * The file name and key are part of the shell's contract — later tickets (REST proxy, WebSocket
 * proxy, sign-in) read the home gateway from here, and never store anything else alongside it.
 */
object GatewayPrefs {

    /** SharedPreferences file name. */
    const val FILE_NAME = "hermes_gateway"

    /** The single key: the normalised home gateway URL. Same string as [GatewayStore]. */
    const val KEY_URL = GatewayStore.KEY_HOME_GATEWAY_URL

    /** The store over the app's private preferences. */
    fun store(context: Context): GatewayStore =
        GatewayStore(SharedPreferencesKeyValueStore(prefs(context)))

    /** The raw preferences, for a test that needs to assert exactly what was written. */
    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
}

/** [KeyValueStore] over SharedPreferences; `apply()` still updates the in-memory map at once. */
class SharedPreferencesKeyValueStore(
    private val prefs: SharedPreferences,
) : KeyValueStore {

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}
