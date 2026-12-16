package best.spaghetcodes.duckdueller.learn

import best.spaghetcodes.duckdueller.bot.features.RodState
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import net.minecraft.entity.player.EntityPlayer

/**
 * The fight cycle from the clips. Every exchange goes:
 *   OPENER  - apart: hold ~6.5 blocks, strafe, rod. Never walks in without an opening. A missed rod just means
 *             another rod; after a few misses it stops rodding and holds/strafes, waiting for them to step in, turn or
 *             whiff (then re-arms the rod after a while).
 *   ENTRY   - something opened up (rod landed, they turned / whiffed / stepped in / are off the sword / are low):
 *             sword out, close in, and if they can't hit back right away, jump so the first hit lands falling (crit).
 *   FIGHT   - sword exchange. press (ahead, combo going, they're low): rods only to keep the combo or finish.
 *             even: the usual rhythm. careful (behind / eating hits): backs out sooner.
 *   RESET   - losing the trade: back out, then a fresh OPENER (gapple there if low and it has one).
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
    private var dealt = 0                              // hits we landed in a row
    private var sinceOurHit = 99                       // ticks since we last hit them
    /** when the current opener started (Classic lets the first rod go straight away) */
    @Volatile var openerAt = 0L; private set
    private var holdSince = -1                         // tick the opener stopped rodding (-1 = still rodding)
    @Volatile var eatingUntil = 0L; private set
    private var lastGap = 0L
    var critTries = 0; private set
    var critHits = 0; private set

    fun reset() {
        phase = Phase.OPENER; mode = "even"; rods = 0; since = 0; taken = 0; farTicks = 0; oppSwingAgo = 99
        critJumpAt = -1; tickNo = 0; critTries = 0; critHits = 0; Mouse.critHold = false
        dealt = 0; holdSince = -1; eatingUntil = 0L; lastGap = 0L
    }

    private fun go(p: Phase, why: String) {
        if (phase == p) return
        phase = p; since = 0; farTicks = 0
        if (p == Phase.OPENER) { rods = 0; holdSince = -1; openerAt = System.currentTimeMillis() }
        if (p != Phase.ENTRY) endCrit()
        Extras.note("${p.name.lowercase()}: $why")
    }

    /** every rod we throw (any reason) */
    fun onCast() { if (phase == Phase.OPENER || phase == Phase.RESET) rods++ }

    /** OPENER: don't walk in past the holding distance (they can come to us). */
    fun holdOff(dist: Float) = phase == Phase.OPENER && dist >= 3.6f &&
        dist < Tune.p("opener_hold") + (if (mode == "careful") 1.0 else 0.0)
    /** RESET: step back out. */
    @Suppress("UNUSED_PARAMETER")
    fun backOff(dist: Float) = false   // backing off with S just ate combos (logs: 22 hp lost, 1 dealt) - the rod breaks combos instead
    /** no rods while committing to the entry, while the opener is holding after its misses, or while eating */
    fun rodAllowed() = phase != Phase.ENTRY && !(phase == Phase.OPENER && holdSince >= 0) && !eating()
    /** rhythm rods (not combo-keeping / finishing ones): off while pressing */
    fun rhythmRods(oppHealth: Float) = !(phase == Phase.FIGHT && mode == "press") || oppHealth <= 4f
    fun eating() = System.currentTimeMillis() < eatingUntil

    fun hud(): String = when (phase) {
        Phase.OPENER -> if (holdSince >= 0) "opener - waiting for an opening" else "opener (rods $rods/${Tune.i("opener_rods")})"
        Phase.ENTRY -> if (critJumpAt >= 0) "entry - jump crit" else "entry"
        Phase.FIGHT -> "fight ($mode)"
        Phase.RESET -> "reset"
    } + if (critTries > 0) "  crits $critHits/$critTries" else ""

    private fun hasGap(p: EntityPlayer) = (0..8).any { p.inventory.getStackInSlot(it)?.unlocalizedName?.lowercase()?.contains("applegold") == true }

    private fun endCrit() { if (critJumpAt >= 0) Movement.stopJumping(); critJumpAt = -1; Mouse.critHold = false }
    fun critJumping() = critJumpAt >= 0

    fun tick(p: EntityPlayer, opp: EntityPlayer, dist: Double, closing: Double, oppHit: Boolean, selfHit: Boolean, rushing: Boolean) {
        tickNo++
        since++
        if (opp.isSwingInProgress && opp.swingProgressInt <= 1) oppSwingAgo = 0 else oppSwingAgo++
        sinceOurHit++
        if (oppHit) { taken = 0; dealt++; sinceOurHit = 0 }
        if (selfHit) { taken++; dealt = 0 }

        val ux = (opp.posX - p.posX) / dist.coerceAtLeast(0.1); val uz = (opp.posZ - p.posZ) / dist.coerceAtLeast(0.1)
        val oyaw = Math.toRadians(opp.rotationYaw.toDouble())
        val theirLook = -Math.sin(oyaw) * -ux + Math.cos(oyaw) * -uz     // 1 = looking straight at us
        val turned = theirLook < 0.35
        val oppItem = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        val noSword = !oppItem.contains("sword")
        val diff = p.health - opp.health
        mode = when {
            taken >= 2 || diff <= -4f -> "careful"
            diff >= 4f || opp.health <= Tune.p("low_hp") || dealt >= 2 || (opp.hurtTime > 0 && dist < 4.0) -> "press"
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
                    dist < 7.0 && opp.health <= Tune.p("low_hp") -> go(Phase.ENTRY, "they're low")
                    // standing off while they bow or rod us from range only loses health: take it to them
                    selfHit && dist > 4.5 -> go(Phase.ENTRY, "they're poking us - go in")
                    dist < 14.0 && oppItem.contains("bow") -> go(Phase.ENTRY, "they're on the bow")
                    // they step in toward us (walking, not the sprint rush the anti-rush rod handles): meet them
                    dist < 4.6 && closing > 0.08 && !RodState.busy() -> go(Phase.ENTRY, "they stepped in")
                }
                // missed rods: after opener_rods with no hit, stop rodding and wait; re-arm after opener_ms
                if (phase == Phase.OPENER) {
                    if (holdSince < 0 && rods >= Tune.i("opener_rods") && !RodState.busy()) {
                        holdSince = tickNo; Extras.note("rods missed - wait for an opening")
                    } else if (holdSince >= 0 && (tickNo - holdSince) * 50 > Tune.i("opener_ms")) {
                        holdSince = -1; rods = 0
                    }
                }
            }
            Phase.ENTRY -> when {
                oppHit && dist < 3.8 -> go(Phase.FIGHT, "first hit in")
                selfHit || dist < 2.2 -> go(Phase.FIGHT, "contact")
                since > 30 && dist > 5.5 -> go(Phase.OPENER, "they got away")
                since > 40 -> go(Phase.FIGHT, "contact")
            }
            Phase.FIGHT -> {
                val need = if (mode == "press") Tune.i("reset_hits") + 1 else Tune.i("reset_hits")
                // the exchange is over the moment we come apart - unless it's our own hit sending them off (that's
                // our combo: keep chasing). Then straight into the next opener, no waiting.
                val ourCombo = sinceOurHit < 12
                farTicks = if (dist > 4.5 || (dist > 3.8 && closing < -0.12)) farTicks + 1 else 0
                when {
                    taken >= need.coerceAtLeast(1) && dist < 5.0 -> go(Phase.RESET, "losing the trade")
                    farTicks >= 2 && !ourCombo -> go(Phase.OPENER, "separated")
                    farTicks >= 2 && dist > 6.5 -> go(Phase.OPENER, "combo dropped")
                }
            }
            Phase.RESET -> when {
                oppHit -> go(Phase.FIGHT, "hit them")
                dist >= 4.0 -> go(Phase.OPENER, "reset done")
                since > 30 -> go(Phase.FIGHT, "can't get out")
            }
        }

        // ---- defensive gapple: low, backed out to a safe distance, they're not closing fast
        val now = System.currentTimeMillis()
        if (Tune.i("def_gap") == 1 && p.health <= Tune.p("gap_hp") && (phase == Phase.RESET || phase == Phase.OPENER) &&
            dist >= 6.0 && closing < 0.15 && now - lastGap > 4000 && !eating() && !RodState.busy() && !Mouse.isUsingProjectile() &&
            p.getActivePotionEffect(net.minecraft.potion.Potion.regeneration) == null && hasGap(p)) {
            lastGap = now; eatingUntil = now + 1900
            Mouse.stopLeftAC()
            best.spaghetcodes.duckdueller.bot.player.Inventory.setInvItem("applegold")
            best.spaghetcodes.duckdueller.utils.TimeUtils.setTimeout(fun () {
                if (p.heldItem?.unlocalizedName?.lowercase()?.contains("applegold") == true) Mouse.rClick(1700)
            }, 110)
            best.spaghetcodes.duckdueller.utils.TimeUtils.setTimeout(fun () {
                best.spaghetcodes.duckdueller.bot.player.Inventory.setInvItem("sword")
                Mouse.startLeftAC()
            }, 1880)
            Extras.note("gapple")
        }
        // they rush us mid-eat: drop it and fight
        if (eating() && dist < 3.5) {
            eatingUntil = 0L; Mouse.rClickUp()
            best.spaghetcodes.duckdueller.bot.player.Inventory.setInvItem("sword"); Mouse.startLeftAC()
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
                Movement.startJumping()
                critJumpAt = tickNo; critTries++; Mouse.critHold = true
                Extras.note("jump crit in")
            }
        }
        if (critJumpAt >= 0) {
            val t = tickNo - critJumpAt
            if (!p.onGround) Movement.stopJumping()
            if (!p.onGround && p.motionY < 0.0) Mouse.critHold = false          // coming down: swing now
            // didn't get off the ground within 2 ticks: forget it, don't hold the swing for nothing
            if (selfHit || t > 16 || (t >= 2 && p.onGround && p.fallDistance == 0f && t < 6) || (t > 3 && p.onGround)) endCrit()
        }
    }
}
