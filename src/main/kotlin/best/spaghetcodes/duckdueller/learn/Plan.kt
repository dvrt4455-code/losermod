package best.spaghetcodes.duckdueller.learn

import best.spaghetcodes.duckdueller.bot.features.RodState
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import net.minecraft.entity.player.EntityPlayer

/**
 * The fight cycle from the clips. Every exchange goes:
 *   OPENER  - apart (5+ blocks): hold the distance, strafe, rod 1-3 times. Don't just walk in.
 *   ENTRY   - something opened up (rod landed, they turned / whiffed / aren't on the sword, or the rods are thrown):
 *             sword out, close in, and if they can't hit back right away, jump so the first hit lands falling (crit).
 *   FIGHT   - sword exchange. Pressing when ahead, careful when behind.
 *   RESET   - losing the trade: back out, then a fresh OPENER. Separating after a fight also starts a new OPENER.
 * Numbers are Tune keys (the trainer moves them). Shown on the HUD as "Plan: ...".
 */
object Plan {
    enum class Phase { OPENER, ENTRY, FIGHT, RESET }

    @Volatile var phase = Phase.OPENER; private set
    @Volatile var mode = "even"; private set          // FIGHT: press / even / careful
    @Volatile var rods = 0; private set               // rods thrown this opener
    private var since = 0                              // ticks in this phase
    private var taken = 0                              // hits taken in a row (not answered)
    private var farTicks = 0
    private var oppSwingAgo = 99                       // ticks since they last swung
    private var critJumpAt = -1                        // tick of our entry jump (-1 = none)
    private var tickNo = 0
    var critTries = 0; private set
    var critHits = 0; private set

    fun reset() {
        phase = Phase.OPENER; mode = "even"; rods = 0; since = 0; taken = 0; farTicks = 0; oppSwingAgo = 99
        critJumpAt = -1; tickNo = 0; critTries = 0; critHits = 0; Mouse.critHold = false
    }

    private fun go(p: Phase, why: String) {
        if (phase == p) return
        phase = p; since = 0; farTicks = 0
        if (p == Phase.OPENER) rods = 0
        if (p != Phase.ENTRY) endCrit()
        Extras.note("${p.name.lowercase()}: $why")
    }

    /** every rod we throw (any reason) */
    fun onCast() { if (phase == Phase.OPENER || phase == Phase.RESET) rods++ }

    /** OPENER: don't walk in past the holding distance (they can come to us). */
    fun holdOff(dist: Float) = phase == Phase.OPENER && dist < Tune.p("opener_hold") && dist >= 3.6f
    /** RESET: step back out. */
    fun backOff(dist: Float) = phase == Phase.RESET && dist < 4.8f
    /** no rods while committing to the entry */
    fun rodAllowed() = phase != Phase.ENTRY

    fun hud(): String = when (phase) {
        Phase.OPENER -> "opener (rods ${rods}/${Tune.i("opener_rods")})"
        Phase.ENTRY -> if (critJumpAt >= 0) "entry - jump crit" else "entry"
        Phase.FIGHT -> "fight ($mode)"
        Phase.RESET -> "reset"
    } + if (critTries > 0) "  crits $critHits/$critTries" else ""

    private fun endCrit() { critJumpAt = -1; Mouse.critHold = false }

    fun tick(p: EntityPlayer, opp: EntityPlayer, dist: Double, closing: Double, oppHit: Boolean, selfHit: Boolean, rushing: Boolean) {
        tickNo++
        since++
        if (opp.isSwingInProgress && opp.swingProgressInt <= 1) oppSwingAgo = 0 else oppSwingAgo++
        if (oppHit) taken = 0
        if (selfHit) taken++

        val ux = (opp.posX - p.posX) / dist.coerceAtLeast(0.1); val uz = (opp.posZ - p.posZ) / dist.coerceAtLeast(0.1)
        val oyaw = Math.toRadians(opp.rotationYaw.toDouble())
        val theirLook = -Math.sin(oyaw) * -ux + Math.cos(oyaw) * -uz     // 1 = looking straight at us
        val turned = theirLook < 0.35
        val oppItem = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        val noSword = !oppItem.contains("sword")
        val diff = p.health - opp.health
        mode = when {
            diff >= 4f || opp.health <= 6f -> "press"
            diff <= -4f -> "careful"
            else -> "even"
        }

        // (before the phase change below, which ends the jump)
        if (critJumpAt >= 0 && oppHit && !p.onGround && p.fallDistance > 0f) { critHits++; Extras.note("jump crit landed") }

        when (phase) {
            Phase.OPENER -> {
                if (dist > 9.0) since = 0                      // still far: the opener starts when it gets near
                when {
                    dist < 3.6 -> go(Phase.FIGHT, "they came in")
                    rushing -> go(Phase.ENTRY, "rod landed")
                    dist < 6.5 && turned -> go(Phase.ENTRY, "they turned")
                    dist < 6.5 && noSword && opp.fishEntity == null -> go(Phase.ENTRY, "they're off the sword")
                    dist < 5.0 && oppSwingAgo in 1..3 && !selfHit -> go(Phase.ENTRY, "they whiffed")
                    rods >= Tune.i("opener_rods") && !RodState.busy() && since > 6 -> go(Phase.ENTRY, "rods thrown")
                    since * 50 > Tune.i("opener_ms") -> go(Phase.ENTRY, "opener timed out")
                }
            }
            Phase.ENTRY -> when {
                oppHit && dist < 3.8 -> go(Phase.FIGHT, "first hit in")
                selfHit || dist < 2.2 -> go(Phase.FIGHT, "contact")
                since > 30 && dist > 5.5 -> go(Phase.OPENER, "they got away")
                since > 40 -> go(Phase.FIGHT, "contact")
            }
            Phase.FIGHT -> {
                val need = when (mode) { "careful" -> Tune.i("reset_hits") - 1; "press" -> Tune.i("reset_hits") + 1; else -> Tune.i("reset_hits") }
                farTicks = if (dist > 5.0) farTicks + 1 else 0
                when {
                    taken >= need.coerceAtLeast(1) && dist < 5.0 -> go(Phase.RESET, "losing the trade")
                    farTicks > 8 -> go(Phase.OPENER, "separated")
                }
            }
            Phase.RESET -> when {
                oppHit -> go(Phase.FIGHT, "hit them")
                dist >= 5.0 -> go(Phase.OPENER, "reset done")
                since > 30 -> go(Phase.FIGHT, "can't get out")
            }
        }

        // ---- entry jump crit: a 1.8 crit only counts while falling, so jump ~crit_lead ticks before they're in reach
        // and hold the swing until we're coming down. Only when they can't punish the jump right away.
        if (phase == Phase.ENTRY && Tune.i("crit_entry") == 1 && critJumpAt < 0 && p.onGround && !Movement.learnedControl &&
            !Mouse.isUsingProjectile() && !RodState.busy()) {
            val safe = opp.hurtTime > 0 || turned || noSword || oppSwingAgo > 8
            val ticksToReach = (dist - 3.2) / closing.coerceAtLeast(0.12)
            val lead = Tune.p("crit_lead")
            if (safe && dist > 3.2 && ticksToReach in (lead - 1.5)..(lead + 1.0)) {
                Movement.startForward(); Movement.startSprinting()
                Movement.singleJump(90)
                critJumpAt = tickNo; critTries++; Mouse.critHold = true
                Extras.note("jump crit in")
            }
        }
        if (critJumpAt >= 0) {
            val t = tickNo - critJumpAt
            if (!p.onGround && p.motionY < 0.0) Mouse.critHold = false          // coming down: swing now
            if (selfHit || t > 16 || (t > 3 && p.onGround)) endCrit()
        }
    }
}
