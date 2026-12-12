package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.bot.player.Mouse
import net.minecraft.entity.player.EntityPlayer

/**
 * "Throw When Opponent Low": once the opponent's health drops to the set value, the bot stops attacking for the rest
 * of the match (no swings, rod, bow or block hits) and lets them win. It keeps looking at them and moving, so it
 * doesn't just freeze.
 */
object ThrowMatch {

    @Volatile var active = false
        private set

    fun reset() {
        active = false
    }

    fun tick(opp: EntityPlayer) {
        if (active || DuckDueller.config?.throwWhenLow != true) return
        val hp = opp.health
        if (hp > 0f && hp <= (DuckDueller.config?.throwHp ?: 4).toFloat()) {
            active = true
            Mouse.stopLeftAC()
            Mouse.rClickUp()
            DebugLog.event("throwing: opponent at ${"%.1f".format(hp)} hp, no more attacks this match")
        }
    }
}
