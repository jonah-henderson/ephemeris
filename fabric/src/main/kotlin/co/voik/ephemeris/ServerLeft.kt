package co.voik.ephemeris

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Forgetting a server once it has been left, on the client's own thread.
 *
 * Fabric says a connection has closed from the network's thread, where nothing drawn from may be changed and no texture
 * let go. A task handed to the client then can be lost, since leaving a level drops what is queued. So the closing is
 * only noted, and [whenLeft] acts at the end of the first tick with no level, or as the next server's level arrives if
 * that comes first, before anything that server sends is read.
 */
object ServerLeft {

    /** Has [forget] run on the client's thread each time a server is left. */
    fun whenLeft(forget: () -> Unit) {
        val isOwed = AtomicBoolean()
        fun forgetIfOwed() {
            if (isOwed.getAndSet(false)) forget()
        }
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ -> isOwed.set(true) }
        ClientTickEvents.END_CLIENT_TICK.register { minecraft -> if (minecraft.level == null) forgetIfOwed() }
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register { _, _ -> forgetIfOwed() }
    }
}
