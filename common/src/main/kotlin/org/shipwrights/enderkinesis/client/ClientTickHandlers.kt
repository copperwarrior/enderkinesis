package org.shipwrights.enderkinesis.client

import dev.architectury.event.events.client.ClientTickEvent
import org.shipwrights.enderkinesis.util.TickHandlers

private val clientPost = TickHandlers(ClientTickEvent.CLIENT_POST) { h -> ClientTickEvent.Client { mc -> h.forEach { it.tick(mc) } } }
private val clientLevelPost = TickHandlers(ClientTickEvent.CLIENT_LEVEL_POST) { h ->
    ClientTickEvent.ClientLevel { level -> h.forEach { it.tick(level) } }
}

fun onClientPostTick(handler: ClientTickEvent.Client) = clientPost.add(handler)

fun onClientLevelPostTick(handler: ClientTickEvent.ClientLevel) = clientLevelPost.add(handler)
