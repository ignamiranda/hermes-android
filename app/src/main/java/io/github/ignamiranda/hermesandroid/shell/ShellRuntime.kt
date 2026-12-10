package io.github.ignamiranda.hermesandroid.shell

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide owner of the loopback [ShellServer].
 *
 * Every later ticket (gateway setup, REST/WS proxy, sign-in, phone behaviours) needs the same
 * server instance and the same port, so ownership lives here rather than in the activity:
 *
 *  - a ticket contributes its routes with [addRoutes] *before* [start] — [ShellServer] installs
 *    them ahead of its SPA catch-all, so `/api`, `/api/ws` and `/auth` win over `index.html`;
 *  - a ticket that needs a different bootstrap (the auth tickets flip [bootGlobals]) sets the
 *    field before [start];
 *  - the activity asks for [url] once the server is up.
 *
 * Routes are frozen at start: a route added while the server runs is a programming error, not a
 * silent no-op, because a half-proxied origin is the failure mode that looks like a gateway bug.
 */
object ShellRuntime {

    private val routes = CopyOnWriteArrayList<ShellRoute>()

    @Volatile
    private var server: ShellServer? = null

    /** The `__HERMES_*` values the next [start] injects. Replaced by the auth tickets. */
    @Volatile
    var bootGlobals: BootGlobals = BootGlobals()

    /** True once the server has been started and not stopped. */
    val isRunning: Boolean
        get() = server != null

    /** The bound loopback port, or 0 while stopped. */
    val port: Int
        get() = server?.boundPort ?: 0

    /** Registers proxy/auth routes. Must happen before [start]. */
    fun addRoutes(vararg modules: ShellRoute) {
        check(server == null) { "ShellRuntime.addRoutes called after start(); routes are frozen" }
        routes.addAll(modules)
    }

    /** Starts the shell server on an ephemeral loopback port and returns that port. */
    @Synchronized
    fun start(bundle: WebappBundle): Int {
        server?.let { return it.boundPort }
        val started = ShellServer(
            bundle = bundle,
            bootGlobals = bootGlobals,
            extraRoutes = routes.toList(),
        )
        started.start()
        server = started
        return started.boundPort
    }

    @Synchronized
    fun stop() {
        val running = server ?: return
        server = null
        running.stop()
    }

    /** A loopback URL for a bundle-relative path, e.g. `url("/")`. */
    fun url(path: String = "/"): String =
        server?.url(path) ?: throw IllegalStateException("ShellRuntime is not running")
}
