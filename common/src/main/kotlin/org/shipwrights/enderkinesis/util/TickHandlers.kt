package org.shipwrights.enderkinesis.util

import dev.architectury.event.Event
import dev.architectury.event.events.common.TickEvent

/** Architectury 9 unreflects and binds each listener on every call; one listener per event avoids ~0.5 ms per tick. */
class TickHandlers<L : Any>(event: Event<L>, dispatcher: (TickHandlers<L>) -> L) {
    @PublishedApi internal val handlers = ArrayList<L>()

    init {
        event.register(dispatcher(this))
    }

    fun add(handler: L) {
        handlers.add(handler)
    }

    inline fun forEach(action: (L) -> Unit) {
        var i = 0
        while (i < handlers.size) action(handlers[i++])
    }
}

private val serverPre = TickHandlers(TickEvent.SERVER_PRE) { h -> TickEvent.Server { s -> h.forEach { it.tick(s) } } }
private val serverPost = TickHandlers(TickEvent.SERVER_POST) { h -> TickEvent.Server { s -> h.forEach { it.tick(s) } } }
private val serverLevelPre = TickHandlers(TickEvent.SERVER_LEVEL_PRE) { h ->
    TickEvent.ServerLevelTick { level -> h.forEach { it.tick(level) } }
}
private val serverLevelPost = TickHandlers(TickEvent.SERVER_LEVEL_POST) { h ->
    TickEvent.ServerLevelTick { level -> h.forEach { it.tick(level) } }
}
private val playerPre = TickHandlers(TickEvent.PLAYER_PRE) { h -> TickEvent.Player { p -> h.forEach { it.tick(p) } } }
private val playerPost = TickHandlers(TickEvent.PLAYER_POST) { h -> TickEvent.Player { p -> h.forEach { it.tick(p) } } }

fun onServerPreTick(handler: TickEvent.Server) = serverPre.add(handler)

fun onServerPostTick(handler: TickEvent.Server) = serverPost.add(handler)

fun onServerLevelPreTick(handler: TickEvent.ServerLevelTick) = serverLevelPre.add(handler)

fun onServerLevelPostTick(handler: TickEvent.ServerLevelTick) = serverLevelPost.add(handler)

fun onPlayerPreTick(handler: TickEvent.Player) = playerPre.add(handler)

fun onPlayerPostTick(handler: TickEvent.Player) = playerPost.add(handler)
