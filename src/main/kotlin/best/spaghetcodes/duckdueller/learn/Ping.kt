package best.spaghetcodes.duckdueller.learn

import best.spaghetcodes.duckdueller.DuckDueller
import net.minecraft.entity.player.EntityPlayer

/**
 * Our real delay to the server. Hypixel's tab list reports ~1 ms, so it's measured instead: in 1.8 the hook only
 * appears on our side once the server has spawned it, so (cast -> our hook shows up) is one round trip plus up to a
 * tick of server processing. Median of the last casts, kept across matches (the connection doesn't change between
 * games).
 *
 * What it changes: what we see of them is ~ping old, so a walking opponent is really closer than shown. Spacing,
 * the "meet them" distance and the rod-safety check all add extra() blocks; the rod lead uses ms.
 */
object Ping {
    private var castAt = 0L
    private val samples = ArrayList<Long>()
    @Volatile var ms = 0; private set
    private var lastNoted = -1000

    fun known() = samples.size >= 3

    /** delay in ms for leads: measured if we have it, else whatever the tab list claims */
    fun leadMs(p: EntityPlayer?): Int {
        if (known()) return ms
        return try { DuckDueller.mc.netHandler?.getPlayerInfo(p?.uniqueID)?.responseTime ?: 0 } catch (e: Exception) { 0 }
    }

    /** extra blocks to keep, from the part of the delay above a normal ~60 ms connection */
    fun extra(): Double = if (!known()) 0.0 else (ms - 60).coerceIn(0, 300) / 1000.0 * Tune.p("ping_space")

    /** delay in ticks (0 if unknown) */
    fun ticks(): Double = if (!known()) 0.0 else ms / 50.0

    fun onCast(p: EntityPlayer?) {
        castAt = if (p != null && p.fishEntity == null) System.currentTimeMillis() else 0L
    }

    fun tick(p: EntityPlayer) {
        if (castAt == 0L) return
        val d = System.currentTimeMillis() - castAt
        if (p.fishEntity != null) {
            castAt = 0L
            // the click itself lands on the next client tick and the server handles it on its next tick: ~40 ms of
            // the measurement isn't the connection
            if (d in 15..900) add((d - 40).coerceAtLeast(0))
        } else if (d > 900) castAt = 0L
    }

    private fun add(v: Long) {
        samples.add(v)
        if (samples.size > 15) samples.removeAt(0)
        val s = samples.sorted()
        ms = s[s.size / 2].toInt()
        if (known() && Math.abs(ms - lastNoted) >= 30) {
            lastNoted = ms
            Extras.note("delay estimate ${ms}ms (${samples.size} rods)")
        }
    }
}
