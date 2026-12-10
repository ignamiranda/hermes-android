package io.github.ignamiranda.hermesandroid.auth

import android.content.Context
import io.github.ignamiranda.hermesandroid.gateway.GatewayPrefs
import io.github.ignamiranda.hermesandroid.shell.ShellRuntime
import io.github.ignamiranda.hermesandroid.shell.ShellServer

/**
 * Process-wide owner of the sign-in flow, mirroring [io.github.ignamiranda.hermesandroid.shell.ShellRuntime].
 *
 * The session must outlive the activity — a rotation must not sign the user out, and the
 * `/callback` route is installed once with the server — but it must not outlive the **process**:
 * there is no storage here and none is reachable from [NativeSignIn]. A restart is a fresh
 * sign-in, which is the shell's reading of "stores no credentials".
 */
object ShellAuth {

    @Volatile
    private var flow: NativeSignIn? = null

    @Volatile
    private var credential: SessionCredential? = null

    /** Builds the one flow for this process. Safe to call from every `onCreate`. */
    @Synchronized
    fun install(context: Context) {
        if (flow != null) return
        val app = context.applicationContext
        val created = NativeSignIn(
            gateway = { GatewayPrefs.store(app).read() },
            redirectBase = {
                if (ShellRuntime.isRunning) {
                    "http://" + ShellServer.LOOPBACK + ":" + ShellRuntime.port
                } else {
                    null
                }
            },
        )
        credential = SessionCredential(created)
        flow = created
    }

    fun signIn(): NativeSignIn =
        checkNotNull(flow) { "ShellAuth.install(context) has not run in this process" }

    /**
     * Drops the outcome callback when there is a flow, and does nothing when there is not.
     * Teardown must never throw: an activity can be destroyed after the process session was
     * reset (a test seam, or a crash before `install` ran), and turning that into a
     * `RuntimeException` in `onDestroy` crashes the app instead of closing it.
     */
    fun clearOutcome() {
        flow?.onOutcome = null
    }

    fun credential(): SessionCredential =
        checkNotNull(credential) { "ShellAuth.install(context) has not run in this process" }

    /** Test seam: forget the process session so a fresh install can be exercised in one JVM. */
    @Synchronized
    fun resetForTest() {
        flow?.signOut()
        flow = null
        credential = null
    }
}
