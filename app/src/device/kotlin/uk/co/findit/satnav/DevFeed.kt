package uk.co.findit.satnav

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.Flow
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.online.Feed

/** Release builds have no made-up positions or closures. */
object DevFeed {
    /** How many times longer than usual to wait for the voice: the emulator is very slow. */
    const val PATIENCE = 1

    class Request(val positions: Flow<Fix>?)

    @Suppress("UNUSED_PARAMETER")
    fun read(context: Context, intent: Intent): Request? = null

    @Suppress("UNUSED_PARAMETER")
    fun feeds(context: Context): List<Feed> = emptyList()

    @Suppress("UNUSED_PARAMETER")
    fun ears(context: Context): Ears.Source? = null
}
