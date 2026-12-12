package net.aechronis.server.events

import net.minestom.server.event.Event

/** A command typed into the server console, fired on the tick thread just before it runs. */
data class ConsoleCommandEvent(
    val command: String,
) : Event
