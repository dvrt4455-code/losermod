package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.HumanCheck
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.Minecraft

/** One rod at a time: a new rod waits until the last one is back on the sword (else its swap-back lands mid-cast). */
object RodState {
    @Volatile var lastCloseNote = 0L
    /** the learned tactics chose this cast ("tac_free"): the hand-written no-rod rules don't apply to it */
    @Volatile var learnedCast = false
    @Volatile var busySince = 0L
    // our hook in the air: from the cast until it's had time to reach them (+ our delay) or the result is known
    @Volatile var castAt = 0L
    @Volatile var flightMs = 0L
    fun inFlight() = castAt != 0L && System.currentTimeMillis() - castAt < flightMs
    fun busy() = busySince != 0L && System.currentTimeMillis() - busySince < 1500
}

interface Rod {

    private val mc_: Minecraft
        get() = Minecraft.getMinecraft()

    private fun farCast(): Boolean {
        val o = best.spaghetcodes.duckdueller.DuckDueller.bot?.opponent() ?: return false
        val p = mc_.thePlayer ?: return false
        return Math.hypot(o.posX - p.posX, o.posZ - p.posZ) >= 4.5
    }

    fun useRod() {
        if (ThrowMatch.active || RodState.busy()) return
        val learned = RodState.learnedCast
        RodState.learnedCast = false
        // original-style approach: on the way in, rods only at the original's distances (5.7-6.5 / 9-9.5)
        run {
            val p = best.spaghetcodes.duckdueller.DuckDueller.mc.thePlayer ?: return@run
            val o = (best.spaghetcodes.duckdueller.DuckDueller.bot as? best.spaghetcodes.duckdueller.bot.bots.Classic)?.opponent() ?: return@run
            if (best.spaghetcodes.duckdueller.learn.Plan.origApproach() &&
                !best.spaghetcodes.duckdueller.learn.Plan.origRodBand(p.getDistanceToEntity(o).toDouble())) return
        }
        if (!learned) run {
            val o = best.spaghetcodes.duckdueller.DuckDueller.bot?.opponent(); val p = mc_.thePlayer
            if (o != null && p != null) {
                val d = Math.hypot(o.posX - p.posX, o.posZ - p.posZ)
                // every rod goes through here (rhythm, "rod back", "they walk in", combo escape...): the 6-block floor
                // at a facing sword applies to all of them - in the 05:15 games 30 rods still started at 4.2-6
                if (best.spaghetcodes.duckdueller.learn.Plan.bandBlocked(d) || best.spaghetcodes.duckdueller.learn.Plan.floorBlock(d)) {
                    val now = System.currentTimeMillis()
                    if (now - RodState.lastCloseNote > 1000) { RodState.lastCloseNote = now; best.spaghetcodes.duckdueller.learn.Extras.note("no rod at %.1f - inside where they hit us from".format(java.util.Locale.ROOT, d)) }
                    return
                }
                if (best.spaghetcodes.duckdueller.learn.Plan.closeExchange(d)) {
                    val now = System.currentTimeMillis()
                    if (now - RodState.lastCloseNote > 1000) { RodState.lastCloseNote = now; best.spaghetcodes.duckdueller.learn.Extras.note("no rod at %.1f mid-exchange - sword / back out first".format(java.util.Locale.ROOT, d)) }
                    return
                }
            }
        }
        RodState.busySince = System.currentTimeMillis()
        best.spaghetcodes.duckdueller.learn.Extras.pickRodAim()
        Mouse.rodJitter = floatArrayOf(RandomUtils.randomDoubleInRange(-0.8, 0.8).toFloat(), RandomUtils.randomDoubleInRange(-0.5, 0.5).toFloat())
        // Clip Style: the quick flick from the clips, rod up for ~0.1-0.27s then straight back to the sword
        val quick = best.spaghetcodes.duckdueller.DuckDueller.config?.clipStyle == true
        // Jack's pace (~2.3 rods/s): tighter swaps and cast, the hook still held exactly until it gets there
        val fast = quick && best.spaghetcodes.duckdueller.learn.Tune.i("rod_fast") == 1
        Mouse.stopLeftAC()
        Mouse.setUsingProjectile(true)
        Mouse.rodAiming = true
        HumanCheck.rodStart(mc_.thePlayer)
        TimeUtils.setTimeout(fun () {
            Inventory.setInvItem("rod")
            HumanCheck.rodSwitched()
            TimeUtils.setTimeout(fun () { castRod(quick, 0) },
                if (fast) RandomUtils.randomIntInRange(42, 62) else if (quick) RandomUtils.randomIntInRange(55, 80) else RandomUtils.randomIntInRange(50, 90))
        }, maxOf(RandomUtils.randomIntInRange(10, 30).toLong(),
            // (a little sooner after the last swap from range, so the rhythm keeps the clips' ~2.3 rods a second even
            // with the hook held out until it lands; never under ~60ms between swaps)
            Inventory.lastSwitch + (if (fast) (if (farCast()) RandomUtils.randomIntInRange(45, 65) else RandomUtils.randomIntInRange(55, 80))
                else if (farCast()) RandomUtils.randomIntInRange(60, 90) else RandomUtils.randomIntInRange(80, 120)) - System.currentTimeMillis()).toInt())
    }

    /**
     * Cast once the crosshair is on (or just about on) where they'll be: against strafers the smooth aim trails
     * behind them, so a cast the moment the rod is out misses. Waits up to rod_wait ticks for the aim to catch up
     * (tolerance ~ their half-width at that distance, scaled by rod_aim_tol), then casts anyway like a person would.
     */
    private fun castRod(quick: Boolean, waited: Int) {
        // never right-click anything but the rod (that's the sword block / wrong-item click)
        val held = mc_.thePlayer?.heldItem?.unlocalizedName?.lowercase() ?: ""
        if (!held.contains("fishing")) {
            Mouse.setUsingProjectile(false)
            Mouse.rodAiming = false
            Inventory.setInvItem("sword")
            RodState.busySince = 0L
            if (StateManager.state == StateManager.States.PLAYING) Mouse.startLeftAC()
            return
        }
        val T = best.spaghetcodes.duckdueller.learn.Tune
        val opp = best.spaghetcodes.duckdueller.DuckDueller.bot?.opponent()
        // they stepped inside their reach while the rod was coming out: call it off, sword back up
        if (opp != null && Math.hypot(opp.posX - mc_.thePlayer.posX, opp.posZ - mc_.thePlayer.posZ).let {
                best.spaghetcodes.duckdueller.learn.Plan.cancelRodNow(it) ||
                    (T.i("cast_recheck") == 1 && (best.spaghetcodes.duckdueller.learn.Plan.bandBlocked(it) || best.spaghetcodes.duckdueller.learn.Plan.floorBlock(it))) }) {
            Mouse.setUsingProjectile(false)
            Mouse.rodAiming = false
            Inventory.setInvItem("sword")
            RodState.busySince = 0L
            if (StateManager.state == StateManager.States.PLAYING) Mouse.startLeftAC()
            best.spaghetcodes.duckdueller.learn.Extras.note("rod called off: they stepped in")
            return
        }
        // the clip's rod: thrown as soon as it's out (waiting for the aim landed less: 14% vs 23%) - only a crosshair
        // that's clearly off them gets one short wait
        val steady = T.i("rod_steady") == 1
        if (steady && opp != null && waited < 1 && Mouse.aimError > 8f) {
            TimeUtils.setTimeout(fun () { castRod(quick, waited + 1) }, RandomUtils.randomIntInRange(40, 60))
            return
        }
        if (!steady && opp != null && waited < T.i("rod_wait")) {
            val dist = mc_.thePlayer.getDistanceToEntity(opp).toDouble().coerceAtLeast(1.0)
            val tol = (Math.toDegrees(Math.atan(0.55 / dist)) * T.p("rod_aim_tol")).coerceIn(1.5, 9.0)
            val badMoment = dist < 6.0 && !best.spaghetcodes.duckdueller.learn.Plan.goodRodMoment() && waited < 2 &&
                !best.spaghetcodes.duckdueller.learn.Plan.closeRodsLanding()
            if (Mouse.aimError > tol || badMoment) {
                TimeUtils.setTimeout(fun () { castRod(quick, waited + 1) }, RandomUtils.randomIntInRange(40, 60))
                return
            }
        }
        HumanCheck.rodCast(mc_.thePlayer, Mouse.aimError, false)
        best.spaghetcodes.duckdueller.learn.Extras.rodCast()
        best.spaghetcodes.duckdueller.learn.Ping.onCast(mc_.thePlayer)
        val r = if (quick) T.jit("rod_hold", 0.25) else RandomUtils.randomIntInRange(100, 200)
        // let the hook ride: switching off the rod removes the hook, so at range keep it out until the hook has had time
        // to reach them (flight ~250ms at 6 blocks, ~450ms at 9). Up close the quick swap back stays
        val castD = opp?.let { Math.hypot(it.posX - mc_.thePlayer.posX, it.posZ - mc_.thePlayer.posZ) } ?: 0.0
        // ...but never inside their reach (+1 block): standing there with the rod out is where most HP went
        val rideSafe = best.spaghetcodes.duckdueller.learn.Tune.i("ride_always") == 1 || castD > best.spaghetcodes.duckdueller.learn.Plan.theirReach() + 1.0 + best.spaghetcodes.duckdueller.learn.Ping.extra()
        if (castD >= 4.5 && !rideSafe) best.spaghetcodes.duckdueller.learn.Extras.note("rod from %.1f - inside their reach, no ride, sword back".format(castD))
        val rideMs = if (castD >= 4.5 && rideSafe) (Mouse.hookTicks(castD) * 50 + (if (T.i("rod_fast") == 1) RandomUtils.randomIntInRange(5, 20) else RandomUtils.randomIntInRange(20, 40))).toInt() else 0
        Mouse.rClick(r)
        RodState.castAt = System.currentTimeMillis()
        RodState.flightMs = (Mouse.hookTicks(castD.coerceAtLeast(2.0)) * 50 + best.spaghetcodes.duckdueller.learn.Ping.ms + 100).toLong()
        TimeUtils.setTimeout(fun () {
            Mouse.setUsingProjectile(false)
            Mouse.rodAiming = false
            // back onto their body: quickly up close (a slow settle left the sword aiming at their feet for most of
            // the next exchange), eased further out where there's time
            val d = opp?.let { Math.hypot(it.posX - mc_.thePlayer.posX, it.posZ - mc_.thePlayer.posZ) } ?: 9.0
            if (steady) {
                // smooth: nothing to settle - the camera never left them
            } else if (d < 5.5) {
                Mouse.rodSettleUntil = System.currentTimeMillis() + RandomUtils.randomIntInRange(40, 80)
                Mouse.swordSnapUntil = System.currentTimeMillis() + 350
            } else Mouse.rodSettleUntil = System.currentTimeMillis() + RandomUtils.randomIntInRange(200, 300)
        }, RandomUtils.randomIntInRange(30, 70))
        val backMs = maxOf(r + if (quick) T.jit("rod_back", 0.5) else RandomUtils.randomIntInRange(250, 400), rideMs).toLong()
        val castAt = System.currentTimeMillis()
        // a hook that has clearly missed (gone, on the ground, or already past them) is reeled in at once at 4-7.5
        // blocks: holding a dead rod there is time they can hit us and we can't hit back
        val earlyOk = T.i("early_reel") == 1 && castD in 4.0..7.5
        fun swapBack() {
            if (mc_.thePlayer.heldItem != null && !mc_.thePlayer.heldItem.unlocalizedName.lowercase().contains("bow")) {
                Inventory.setInvItem("sword")
                HumanCheck.rodBack()
            }
            RodState.busySince = 0L
            TimeUtils.setTimeout(fun () {
                if (StateManager.state == StateManager.States.PLAYING) {
                    Mouse.startLeftAC()
                }
            }, if (quick) RandomUtils.randomIntInRange(30, 70) else RandomUtils.randomIntInRange(100, 150))
        }
        var hookSeen = false
        fun hookDone(): Boolean {
            val pl = mc_.thePlayer ?: return true
            // (with our delay the hook shows up late: no hook yet isn't a miss, only one that was out and is gone)
            val h = pl.fishEntity ?: return hookSeen
            hookSeen = true
            if (h.caughtEntity != null || h.onGround || h.isInWater) return true
            return Math.hypot(h.posX - pl.posX, h.posZ - pl.posZ) > castD + 1.2
        }
        fun poll() {
            val el = System.currentTimeMillis() - castAt
            if (el >= backMs) { swapBack(); return }
            if (earlyOk && el >= r + 120 && hookDone()) {
                val h = mc_.thePlayer?.fishEntity
                if (h?.caughtEntity == null) best.spaghetcodes.duckdueller.learn.Extras.note("hook missed at %.1f - reel in early".format(java.util.Locale.ROOT, castD))
                swapBack(); return
            }
            TimeUtils.setTimeout(fun () { poll() }, 50)
        }
        TimeUtils.setTimeout(fun () { poll() }, minOf(backMs, (r + 120).toLong()).toInt())
    }

}
