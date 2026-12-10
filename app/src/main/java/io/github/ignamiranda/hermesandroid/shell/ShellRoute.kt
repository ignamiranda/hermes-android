package io.github.ignamiranda.hermesandroid.shell

import io.ktor.server.routing.Routing

/**
 * A route table extension point for later tickets (REST proxy, WebSocket proxy, auth handoff).
 *
 * [ShellServer] installs every supplied [ShellRoute] *before* its SPA catch-all, so a route
 * scoped to `/api`, `/api/ws`, or `/auth` wins over the index fallback without touching
 * [ShellServer]. A proxy ticket only has to add its routes here:
 *
 * ```
 * ShellServer(bundle, extraRoutes = listOf(ShellRoute { routing ->
 *     routing.route("/api") { get("{path...}") { call.respondProxy(call) } }
 * }))
 * ```
 */
fun interface ShellRoute {
    fun install(routing: Routing)
}
