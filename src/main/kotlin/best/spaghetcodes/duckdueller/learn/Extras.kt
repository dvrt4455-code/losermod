package best.spaghetcodes.duckdueller.learn

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.features.Rod
import best.spaghetcodes.duckdueller.bot.features.RodState
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import net.minecraft.entity.projectile.EntityFishHook
import net.minecraft.entity.player.EntityPlayer

/**
 * Classic extras, each with timings the trainer tunes (Tune / TUNE_SPACE):
 *  - rod-hit rush: when our rod hooks them, sprint straight in and swing the moment they're in reach (the clips' combo start)
 *  - rod dodge: when their hook is flying at us, strafe out of its line (or jump)
 *  - combo escape: after taking several hits in a row without answering, cast a rod to break their combo
 * and a short text of what the bot is doing, for the on-screen tactics HUD.
 */
object Extras {
    // ---- HUD
    @Volatile var hudLine = ""
    @Volatile var hudEvent = ""
    @Volatile var hudEventUntil = 0L
    private val MOVES = arrayOf("own", "push", "push+L", "push+R", "hold+L", "hold+R", "back", "back+L", "back+R", "stand")
    private val HITS = arrayOf("keep", "W-tap", "S-tap", "block-hit", "long W-tap")
    private val JUMPS = arrayOf("ground", "jump in", "jump-reset")
    private val ITEMS = arrayOf("sword", "rod", "bow")

    private val recent = java.util.ArrayDeque<Pair<Long, String>>()
    var lagbacks = 0; private set

    /** something the fight plan decided (HUD + debug log) */
    fun note(s: String) = event(s)

    private fun event(s: String) {
        hudEvent = s; hudEventUntil = System.currentTimeMillis() + 900
        val now = System.currentTimeMillis()
        recent.addLast(Pair(now, s)); while (recent.size > 20) recent.removeFirst()
        best.spaghetcodes.duckdueller.bot.DebugLog.event("extras: $s")
    }

    /** The server pulled us back: write down everything that was going on, so the cause can be found. */
    fun lagback() {
        val p = DuckDueller.mc.thePlayer ?: return
        if (tickNo < 60) return  // the teleport into the arena at the start
        lagbacks++
        val now = System.currentTimeMillis()
        val g = DuckDueller.mc.gameSettings
        val clicks1s = Mouse.clickTimes.count { now - it < 1000 }
        val clicksTick = Mouse.clickTimes.count { now - it < 50 }
        val held = p.heldItem?.unlocalizedName?.removePrefix("item.") ?: "nothing"
        val keys = listOf("W" to g.keyBindForward, "S" to g.keyBindBack, "A" to g.keyBindLeft, "D" to g.keyBindRight,
            "jump" to g.keyBindJump, "sprintKey" to g.keyBindSprint).filter { it.second.isKeyDown }.joinToString(" ") { it.first }
        val ev = recent.filter { now - it.first < 1500 }.joinToString("; ") { "${it.second} (${now - it.first}ms ago)" }
        val opp = DuckDueller.bot?.opponent()
        val dist = if (opp != null) "%.1f".format(java.util.Locale.ROOT, p.getDistanceToEntity(opp)) else "?"
        val msg = "LAGBACK #$lagbacks: keys[$keys] sprinting=${p.isSprinting} ground=${p.onGround} hurt=${p.hurtTime} " +
            "held=$held rodBusy=${RodState.busy()} usingItem=${p.isUsingItem} clicks/s=$clicks1s clicksThisTick=$clicksTick " +
            "rush=${rushTicks > 0} dodge=$dodgeDir/$dodgeTicks tacticsKeys=${Movement.learnedControl} dist=$dist " +
            "speed=${"%.3f".format(java.util.Locale.ROOT, Math.hypot(p.posX - p.lastTickPosX, p.posZ - p.lastTickPosZ))} " +
            "ping~${Ping.ms}ms(measured) " +
            "recent: ${if (ev.isEmpty()) "none" else ev}"
        best.spaghetcodes.duckdueller.bot.DebugLog.flag(msg)
        hudEvent = "LAGBACK #$lagbacks"; hudEventUntil = now + 1500
    }

    // ---- state
    private var lastOppHurt = 0
    private var lastSelfHurt = 0
    private var rushTicks = 0
    private var rushDelay = -1
    private var tradeRerod = 0
    private val theirRodHits = java.util.ArrayDeque<Long>()   // ticks left to rod them again after an even rod trade
    private var hitsInARow = 0
    private val dodged = HashSet<Int>()
    private var oppHadRod = false
    private var dodgeDir = 0
    private var dodgeTicks = 0
    // anti-rush: rod a sword rusher early enough that the sword is back before they arrive
    private var arArmed = true          // one try per approach (re-armed once they're back out of range)
    private var arAt = -1               // tick we cast at them (-1 = none pending)
    private var arTries = 0
    private var arHits = 0
    private var arBaits = 0
    private var arCloseAtCast = 0.0
    private var tickNo = 0
    // trades: ticks since they last hit us (a rod hit that comes with one of theirs is even, not an opening)
    private var sinceSelfHit = 99
    private var roddedTicks = 0          // their rod just got us: out of their line, rod back as they come in
    private var rodBackDone = false
    private var meetDone = false
    private var rushFromRod = false      // the current rush is a rod-hit rush (an opening), not a step-in         // one sidestep per rush
    private var lastOpenerSeen = 0L

    fun reset() {
        lastOppHurt = 0; lastSelfHurt = 0; rushTicks = 0; rushDelay = -1; hitsInARow = 0; tradeRerod = 0; theirRodHits.clear()
        dodged.clear(); dodgeDir = 0; dodgeTicks = 0; hudLine = ""; hudEvent = ""; airShare = 0.0
        arArmed = true; arAt = -1; arTries = 0; arHits = 0; arBaits = 0; tickNo = 0; leadMul = 1.0 + (leadMul - 1.0) * 0.7; lastCastTick = -99; latHist.clear();
        sinceSelfHit = 99; roddedTicks = 0; rodBackDone = false; meetDone = false; lastOpenerSeen = 0L; lagbacks = 0; recent.clear()
        Plan.reset()
        if (oddsLoaded) saveOdds()
        matchOdds[0] = Odds(); matchOdds[1] = Odds(); matchOdds[2] = Odds(); pendingCast = -1; pending.clear(); latTick.clear(); hookId = -1
    }

    fun rushing() = rushTicks > 0 || rushDelay >= 0

    /** share of recent ticks the opponent spent in the air (strafe-jumpers ~0.4+) */
    @Volatile var airShare = 0.0; private set

    // ---- how often our rods actually land (rods miss: a close rod is only worth it if it's likely to hit)
    // Two kinds of moment, since strafers are much harder to hook: them strafing hard, or not. Per opponent (this
    // match), leaning on the session-wide rate until there are a few casts against them.
    private class Odds { var hits = 0; var casts = 0 }
    private val matchOdds = arrayOf(Odds(), Odds(), Odds())
    private val sessionOdds = arrayOf(Odds(), Odds(), Odds())
    private var oddsLoaded = false
    @Volatile private var lastAirborne = false
    private val oddsFile get() = java.io.File(Learn.dir, "rod-odds.txt")

    /** kind of moment: 0 steady, 1 strafing hard, 2 in the air (strafe-jumping) */
    private fun kindOf(lateral: Double, airborne: Boolean) = if (airborne) 2 else if (lateral > 0.12) 1 else 0

    private fun loadOdds() {
        if (oddsLoaded) return
        oddsLoaded = true
        try {
            val v = oddsFile.readText().trim().split(Regex("\\s+")).map { it.toInt() }
            for (k in 0 until 3) if (v.size >= 2 * k + 2) {
                // older numbers count for less as time goes on (cap), so it keeps adapting
                sessionOdds[k].hits = minOf(v[2 * k], 200); sessionOdds[k].casts = minOf(v[2 * k + 1], 400)
            }
        } catch (e: Exception) { }
    }

    private fun saveOdds() {
        try {
            oddsFile.parentFile?.mkdirs()
            oddsFile.writeText(sessionOdds.joinToString(" ") { "${it.hits} ${it.casts}" })
        } catch (e: Exception) { }
    }
    /** one record per cast: rods go out faster than they can be judged, so each waits for its own result (a new
     *  cast used to mark the last one as missed and its hit went to the new one - that skewed the lead learning) */
    private class Cast(val tick: Int, val kind: Int, val dist: Double, val lat: Double, val latSigned: Double,
                       val air: Boolean, val good: Boolean, val learnedAim: Boolean, val aimErr: Double)
    private val pending = ArrayList<Cast>()
    private var pendingCast = -1      // (kept for reset) tick of the oldest cast waiting
    @Volatile private var lastLateral = 0.0

    fun rodCast() {
        Plan.onCast()
        pending.add(Cast(tickNo, kindOf(lastLateral, lastAirborne), lastDistX, lastLateral, latHist.lastOrNull() ?: 0.0,
            lastAirborne, Plan.goodRodMoment(), Mouse.rodAimLearnedNow, Mouse.aimError.toDouble()))
        if (pending.size > 4) settle(pending[0], false)
        lastCastTick = tickNo
    }
    // ---- where our rods land best (distance bands), so the spacing can lean toward it
    private val bandEdges = doubleArrayOf(4.5, 6.0, 7.5, 9.0)
    private val bandMid = doubleArrayOf(4.0, 5.25, 6.75, 8.25, 9.5)
    private val bandHits = IntArray(5); private val bandCasts = IntArray(5)
    private var bandsLoaded = false
    private fun band(d: Double): Int { var i = 0; while (i < bandEdges.size && d >= bandEdges[i]) i++; return i }
    private fun loadBands() {
        if (bandsLoaded) return
        bandsLoaded = true
        try {
            java.io.File(Learn.dir, "rod-casts.csv").readLines().drop(1).takeLast(800).forEach { l ->
                val r = l.split(","); if (r.size >= 7) { val b = band(r[1].toDouble()); bandCasts[b]++; if (r[6] == "1") bandHits[b]++ }
            }
        } catch (e: Exception) { }
    }
    /** the distance our rods land best from (needs a few casts in a band), or null; never closer than 5 */
    fun bestRodDist(): Double? {
        loadBands()
        var best = -1; var bestRate = 0.0
        for (i in 1 until 5) {
            if (bandCasts[i] < 8) continue
            val rate = (bandHits[i] + 1.0) / (bandCasts[i] + 3.0)
            if (rate > bestRate + 0.02) { bestRate = rate; best = i }
        }
        return if (best < 0) null else bandMid[best]
    }
    private val latHist = ArrayList<Double>()          // their signed sideways speed, one per tick (for miss reasons)
    private val latTick = ArrayList<Int>()             // the tick of each latHist entry
    /** lead multiplier learned this match from how our rods miss: they turn before it lands -> lead less,
     *  they keep going and it lands behind them -> lead more */
    @Volatile var leadMul = 1.0; private set
    private var lastCastTick = -99
    @Volatile private var lastDistX = 0.0

    private fun settle(c: Cast, hit: Boolean) {
        pending.remove(c)
        val castDist = c.dist; val castLat = c.lat; val castAir = c.air; val castGood = c.good; val castLatSigned = c.latSigned
        // why did it miss? where they were going when the hook got there vs when we threw it
        var why = ""
        if (!hit && !castAir && Math.abs(castLatSigned) > 0.06 && c.aimErr < 4.0 && !c.learnedAim) {
            val arrive = (best.spaghetcodes.duckdueller.bot.player.Mouse.hookTicks(castDist) + Ping.ticks()).toInt().coerceAtLeast(1)
            val idx = latTick.indexOfFirst { it >= c.tick + arrive }
            val then = (if (idx >= 0) latHist[idx] else latHist.lastOrNull()) ?: castLatSigned
            if (Math.signum(then) != Math.signum(castLatSigned) && Math.abs(then) > 0.03) {
                leadMul = (leadMul * 0.94).coerceIn(0.7, 1.25); why = " (they turned before it got there: lead less, x%.2f)".format(java.util.Locale.ROOT, leadMul)
            } else if (Math.abs(then) > 0.06) {
                leadMul = (leadMul * 1.05).coerceIn(0.7, 1.25); why = " (they kept going: lead more, x%.2f)".format(java.util.Locale.ROOT, leadMul)
            }
        }
        Plan.onRodResult(hit, castDist)
        // learned vs calculated aim: which one lands more (saved across restarts)
        try {
            loadAim(); val k = if (c.learnedAim) 0 else 1
            aimCasts[k]++; if (hit) aimHits[k]++
            if (aimCasts[k] > 300) { aimCasts[k] /= 2; aimHits[k] /= 2 }
            aimFile.writeText("${aimHits[0]} ${aimCasts[0]} ${aimHits[1]} ${aimCasts[1]}")
        } catch (e: Exception) { }
        // every cast, for the trainer (which casts land: distance, their sideways speed, air, the moment)
        event("rod %s: d=%.1f side=%.2f air=%s moment=%s".format(java.util.Locale.ROOT, if (hit) "LANDED" else "missed",
            castDist, castLat, castAir, if (castGood) "good" else "strafing") + why)
        try {
            val f = java.io.File(Learn.dir, "rod-casts.csv")
            if (!f.exists()) f.writeText("time,dist,side,air,good,ping,hit,model\n")
            f.appendText("%d,%.2f,%.3f,%d,%d,%d,%d,%s\n".format(java.util.Locale.ROOT, System.currentTimeMillis() / 1000, castDist, castLat,
                if (castAir) 1 else 0, if (castGood) 1 else 0, Ping.ms, if (hit) 1 else 0, Learn.modelTag().replace(",", ";")))
        } catch (e: Exception) { }
        try {
            loadBands()
            val b = band(castDist)
            bandCasts[b]++; if (hit) bandHits[b]++
        } catch (e: Exception) { }
        for (o in arrayOf(matchOdds[c.kind], sessionOdds[c.kind])) { o.casts++; if (hit) o.hits++ }
        // keep the long-run numbers recent: halve them once they get large
        val s = sessionOdds[c.kind]
        if (s.casts > 400) { s.casts /= 2; s.hits /= 2 }
    }

    // ---- learned rod aim vs the calculated one: hits / casts for each (0 = learned, 1 = calculated)
    private val aimHits = IntArray(2); private val aimCasts = IntArray(2)
    private var aimLoaded = false
    private val aimFile get() = java.io.File(Learn.dir, "rod-aim.txt")
    private fun loadAim() {
        if (aimLoaded) return
        aimLoaded = true
        try { val v = aimFile.readText().trim().split(Regex("\\s+")).map { it.toInt() }
            aimHits[0] = v[0]; aimCasts[0] = v[1]; aimHits[1] = v[2]; aimCasts[1] = v[3] } catch (e: Exception) { }
    }
    /** pick the aim for the next cast: try both until each has some casts, then the one that lands more
     *  (still the other one now and then, in case it got better) */
    fun pickRodAim() {
        loadAim()
        val rate = { k: Int -> (aimHits[k] + 1.0) / (aimCasts[k] + 3.0) }
        Mouse.useLearnedRodAim = when {
            aimCasts[0] < 15 || aimCasts[1] < 15 -> Math.random() < 0.5
            Math.random() < 0.1 -> rate(0) < rate(1)
            else -> rate(0) > rate(1)
        }
    }

    /** Chance our next rod lands, against how they're moving right now. */
    fun rodChance(lateral: Double, airborne: Boolean = lastAirborne): Double {
        loadOdds()
        val k = kindOf(lateral, airborne)
        val s = sessionOdds[k]; val m = matchOdds[k]
        // prior: what's been seen before (saved across restarts, weight 4), or a neutral guess before that
        val prior = if (s.casts >= 6) (s.hits + 1.0) / (s.casts + 2.0) else when (k) { 1 -> 0.4; 2 -> 0.45; else -> 0.55 }
        return (m.hits + prior * 4.0) / (m.casts + 4.0)
    }

    // ---- where our hook actually went: followed every tick while it flies, closest pass to their body recorded
    private var hookId = -1
    private var hookTicks = 0
    private var hookBest = 99.0; private var hookSide = 0.0; private var hookAlong = 0.0; private var hookUp = 0.0
    private var hookDist = 0.0; private var hookUx = 0.0; private var hookUz = 0.0; private var hookTouched = false
    private fun trackHook(p: EntityPlayer, opp: EntityPlayer) {
        val h = p.fishEntity
        if (h != null && h.entityId != hookId) {
            if (hookId >= 0) reportHook()
            hookId = h.entityId; hookTicks = 0; hookBest = 99.0; hookTouched = false
            val dx = opp.posX - p.posX; val dz = opp.posZ - p.posZ; val d = Math.hypot(dx, dz).coerceAtLeast(0.1)
            hookDist = d; hookUx = dx / d; hookUz = dz / d
        }
        if (h == null) { if (hookId >= 0) reportHook(); return }
        hookTicks++
        if (hookTicks > 25 || hookTouched) return
        if (h.caughtEntity === opp) { hookTouched = true; hookBest = 0.0; hookSide = 0.0; hookAlong = 0.0; hookUp = 0.0; return }
        // relative to them: sideways (+ = to their right as we see it), along our line (+ = past them), height
        // outside their body (+ = over their head, - = under their feet), from the box edges (0.3 wide, 1.8 tall)
        val rx = h.posX - opp.posX; val rz = h.posZ - opp.posZ
        val side = rx * -hookUz + rz * hookUx
        val along = rx * hookUx + rz * hookUz
        val up = when { h.posY > opp.posY + 1.8 -> h.posY - (opp.posY + 1.8); h.posY < opp.posY -> h.posY - opp.posY; else -> 0.0 }
        val flat = Math.hypot(Math.max(0.0, Math.abs(side) - 0.3), Math.max(0.0, Math.abs(along) - 0.3))
        val miss = Math.hypot(flat, up)
        if (miss < hookBest) { hookBest = miss; hookSide = side; hookAlong = along; hookUp = up }
    }
    // ---- rod aim correction from where the hooks actually go: an offset (blocks sideways, blocks up) per opponent and
    // distance band, pushed against each measured miss. Steps shrink as rods start landing.
    private class Fix(var side: Double = 0.0, var up: Double = 0.0, var n: Int = 0, var hits: Int = 0)
    private val fixes = HashMap<String, Fix>()
    private var fixesLoaded = false
    private val fixFile get() = java.io.File(Learn.dir, "rod-aim-fix.txt")
    @Volatile private var oppName = ""
    private fun fixBand(d: Double) = if (d < 4.5) 0 else if (d < 6.5) 1 else 2
    private fun loadFixes() {
        if (fixesLoaded) return
        fixesLoaded = true
        try { fixFile.readLines().forEach { l -> val p = l.split("\t")
            if (p.size == 5) fixes[p[0]] = Fix(p[1].toDouble(), p[2].toDouble(), p[3].toInt(), p[4].toInt()) } } catch (e: Exception) { }
    }
    private fun saveFixes() {
        try {
            val keep = fixes.entries.filter { it.key.startsWith("_all") }.map { it.toPair() } +
                fixes.entries.filter { !it.key.startsWith("_all") }.map { it.toPair() }.takeLast(600)
            fixFile.writeText(keep.joinToString("\n") { (k, f) -> "$k\t${f.side}\t${f.up}\t${f.n}\t${f.hits}" })
        } catch (e: Exception) { }
    }
    /** (yaw degrees, pitch degrees) to add to the rod aim at this distance: this player's fix once there are a few of
     *  their hooks, else everyone's */
    fun rodAimFix(dist: Double): FloatArray {
        loadFixes()
        val b = fixBand(dist)
        // one correction for everyone (per player didn't carry over: players rarely come back)
        val f = fixes["_all|$b"] ?: return floatArrayOf(0f, 0f)
        val d = dist.coerceAtLeast(1.0)
        // + side = aim further right (yaw up); + up = aim higher (pitch down is +, so minus)
        return floatArrayOf(Math.toDegrees(Math.atan(f.side / d)).toFloat(), (-Math.toDegrees(Math.atan(f.up / d))).toFloat())
    }
    private fun learnAimFix() {
        loadFixes()
        val rate = Tune.p("rod_fix_rate")
        if (rate <= 0.0) return
        val hit = hookBest < 0.05
        // the miss: sideways past their edge, and height (over / under; landing short = it dropped too early: aim higher)
        val sErr = if (hit || Math.abs(hookSide) <= 0.3) 0.0 else (Math.abs(hookSide) - 0.3) * Math.signum(hookSide)
        var uErr = if (hit) 0.0 else hookUp
        if (!hit && hookUp == 0.0 && hookAlong < -0.3) uErr = -minOf(0.5, (-hookAlong - 0.3) * 0.3)
        val b = fixBand(hookDist)
        for (k in listOf("_all|$b")) {
            val f = fixes.getOrPut(k) { Fix() }
            f.n++; if (hit) f.hits++
            // smaller steps once it lands often (settles on what works instead of jumping around)
            val step = rate / (1.0 + f.hits * 0.15)
            f.side = (f.side - step * sErr).coerceIn(-1.0, 1.0)
            f.up = (f.up - step * uErr).coerceIn(-0.8, 0.8)
        }
        val f = fixes["_all|$b"]!!
        if (!hit && (Math.abs(sErr) > 0 || uErr != 0.0))
            event("rod aim fix (%s blocks): aim %.2f %s, %.2f %s".format(java.util.Locale.ROOT,
                arrayOf("<4.5", "4.5-6.5", "6.5+")[b], Math.abs(f.side), if (f.side >= 0) "right" else "left", Math.abs(f.up), if (f.up >= 0) "higher" else "lower"))
        saveFixes()
    }

    private fun reportHook() {
        val id = hookId; hookId = -1
        if (id < 0 || hookBest > 50) return
        fun f(v: Double) = "%.2f".format(java.util.Locale.ROOT, v)
        val where = if (hookBest < 0.05) "on them" else listOfNotNull(
            if (Math.abs(hookSide) > 0.3) "${f(Math.abs(hookSide) - 0.3)} ${if (hookSide > 0) "right" else "left"}" else null,
            if (Math.abs(hookAlong) > 0.3) "${f(Math.abs(hookAlong) - 0.3)} ${if (hookAlong > 0) "past them" else "short"}" else null,
            if (hookUp > 0) "${f(hookUp)} over their head" else if (hookUp < 0) "${f(-hookUp)} under their feet" else null
        ).joinToString(", ")
        event("hook from %.1f went: %s".format(java.util.Locale.ROOT, hookDist, where))
        learnAimFix()
        try {
            val file = java.io.File(Learn.dir, "rod-hooks.csv")
            if (!file.exists()) file.writeText("time,dist,miss,side,along,up,ping\n")
            file.appendText("%d,%.2f,%.3f,%.3f,%.3f,%.3f,%d\n".format(java.util.Locale.ROOT, System.currentTimeMillis() / 1000,
                hookDist, hookBest, hookSide, hookAlong, hookUp, Ping.ms))
        } catch (e: Exception) { }
    }

    /** Every tick of a classic match. */
    fun tick(p: EntityPlayer, opp: EntityPlayer) {
        oppName = opp.name ?: ""
        trackHook(p, opp)
        val dx = opp.posX - p.posX; val dz = opp.posZ - p.posZ
        val dist = Math.sqrt(dx * dx + dz * dz)
        lastDistX = dist
        val oppHit = opp.hurtTime > lastOppHurt
        val selfHit = p.hurtTime > lastSelfHurt
        lastOppHurt = opp.hurtTime; lastSelfHurt = p.hurtTime
        sinceSelfHit = if (selfHit) 0 else sinceSelfHit + 1
        Ping.tick(p)
        val oppHeld = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        // their hook on us, or flying at us from close by
        val theirHook = opp.fishEntity
        val theirHookOnUs = theirHook != null && (theirHook.caughtEntity === p ||
            (Math.hypot(theirHook.posX - p.posX, theirHook.posZ - p.posZ) < 2.5 && theirHook.caughtEntity == null && !theirHook.onGround))

        // ---- did our rod land? (hit while the rod's still out / the hook has them, within ~0.6 s of the cast)
        val ovx0 = opp.posX - opp.lastTickPosX; val ovz0 = opp.posZ - opp.lastTickPosZ
        val latSigned = ovx0 * -(dz / dist.coerceAtLeast(0.1)) + ovz0 * (dx / dist.coerceAtLeast(0.1))
        lastLateral = Math.abs(latSigned)
        latHist.add(latSigned); latTick.add(tickNo); if (latHist.size > 40) { latHist.removeAt(0); latTick.removeAt(0) }
        lastAirborne = !opp.onGround
        // how much of the time they're in the air (strafe-jumper?)
        airShare = airShare * 0.97 + (if (opp.onGround) 0.0 else 0.03)

        // ---- hit them in the air: an airborne player who gets hit flies further and lands later - push in
        if (Tune.i("air_push") == 1 && !opp.onGround && dist in 3.0..5.0 && !Movement.learnedControl && Plan.phase != Plan.Phase.OPENER &&
            !Mouse.isUsingProjectile() && !RodState.busy()) {
            Movement.startForward()
            if (p.onGround) Movement.startSprinting()
        }
        if (pending.isNotEmpty()) {
            val holdingRod = p.heldItem?.unlocalizedName?.lowercase()?.contains("fishing") == true
            // a hit goes to the oldest cast whose hook could have got there by now (hook flight + our delay)
            // each cast's window: its hook's flight time to them + our delay + a little (far hooks take 8-9 ticks)
            fun window(c: Cast) = maxOf(6, Mouse.hookTicks(c.dist).toInt() + 3) + Ping.ticks().toInt()
            if (oppHit && (holdingRod || p.fishEntity?.caughtEntity === opp || dist > 3.4)) {
                val c = pending.firstOrNull { tickNo - it.tick <= window(it) + 1 &&
                    tickNo - it.tick >= (best.spaghetcodes.duckdueller.bot.player.Mouse.hookTicks(it.dist) * 0.5).toInt() }
                    ?: pending.firstOrNull { tickNo - it.tick <= window(it) + 1 }
                if (c != null) settle(c, true)
            }
            for (c in pending.toList()) if (tickNo - c.tick > window(c)) settle(c, false)
        }

        // ---- rod-hit rush
        val hook = p.fishEntity
        val rodJustOut = tickNo - lastCastTick <= 6 + Ping.ticks().toInt()
        if (oppHit && dist > 3.2 && (hook != null || Mouse.isUsingProjectile() || rodJustOut) && Tune.i("rodhit_rush") == 1) {
            // only ours if they didn't get us too: a rod trade is even, and charging in on even terms lost every one
            // of those exchanges in the logs
            val traded = sinceSelfHit <= Tune.i("trade_window") || p.hurtTime > 0 || theirHookOnUs
            if (traded) { if (!(Tune.i("trade_follow") == 1 && p.hurtTime == 0 && Plan.followIn(dist))) { event("rod trade - even, no rush"); tradeRerod = 14 } }
            // from further out they've recovered and face us before we arrive (in the logs they hit first in half of
            // those pushes): the landed rod is free knockback, keep rodding
            else if (dist > Tune.p("rush_max_dist") && !Plan.cornered()) { if (!Plan.followIn(dist)) event("rod landed from %.1f - too far to push, keep rodding".format(java.util.Locale.ROOT, dist)) }
            // only if we get there while they're still knocked back: run time to their reach + our delay vs their
            // hurt time left. In the logs the late rushes got hit on arrival ("they hit back - stop the rush", 8 hp)
            else if (Tune.i("rush_reach") == 1 && (dist - 3.0) / 0.28 + Ping.ticks() + Tune.i("rodhit_delay") > opp.hurtTime + Tune.p("rush_slack")) {
                if (!Plan.followIn(dist)) event("rod landed from %.1f - can't get there before they recover, keep rodding".format(java.util.Locale.ROOT, dist)) }
            else { rushDelay = Tune.i("rodhit_delay"); rushFromRod = true; event("rod hit -> rush") }
        }
        // they hit back while we're on the way in (and we haven't reached them): stop the charge
        if ((rushDelay >= 0 || rushTicks > 0) && selfHit && dist > 3.4) {
            rushDelay = -1; rushTicks = 0; event("they hit back - stop the rush")
        }
        if (rushDelay >= 0) {
            if (rushDelay == 0) { rushTicks = 12; rushDelay = -1 } else rushDelay--
        }
        if (rushTicks > 0) {
            rushTicks--
            if (!Movement.learnedControl) { Movement.startForward(); if (p.onGround || p.isSprinting) Movement.startSprinting() }
            val on = DuckDueller.mc.objectMouseOver?.entityHit === opp
            if (on && dist < 3.3 && !Mouse.isUsingProjectile()) { Mouse.leftClick(); rushTicks = 0 }
            if (dist < 2.0) rushTicks = 0
        }

        // ---- anti-rush: they sprint straight at us, sword out, closing fast -> rod them early, sidestep, then go in
        tickNo++
        val ux = dx / dist.coerceAtLeast(0.1); val uz = dz / dist.coerceAtLeast(0.1)
        val ovx = opp.posX - opp.lastTickPosX; val ovz = opp.posZ - opp.lastTickPosZ
        val svx = p.posX - p.lastTickPosX; val svz = p.posZ - p.lastTickPosZ
        val closing = -((ovx - svx) * ux + (ovz - svz) * uz)          // how fast the gap shrinks, blocks/tick
        val theirLat = Math.abs(ovx * -uz + ovz * ux)                 // their sideways speed (strafing in?)
        // ---- after an even rod trade: in the 02:37-02:47 games the next 1.5 s went 44 hp taken for 12 dealt - both
        // knocked back, they walked in, we stood. Rod them again as they come, as soon as our flinch allows (the floor
        // rule still applies inside useRod).
        if (tradeRerod > 0) {
            tradeRerod--
            if (Tune.i("trade_rerod") == 1 && !RodState.busy() && !Plan.eating() && !Mouse.isUsingProjectile() &&
                p.hurtTime <= Tune.i("rod_hurt_max") && dist in Tune.p("rod_floor")..9.5 && closing > 0.03) {
                tradeRerod = 0
                Plan.forceRod(); (DuckDueller.bot as? Rod)?.useRod()
                event("rod trade - rod them as they come")
            }
        }
        if (dist > 9.0) arArmed = true
        // every new opener is a new exchange: the anti-rush rod is ready again
        if (Plan.openerAt != lastOpenerSeen) { lastOpenerSeen = Plan.openerAt; if (dist > 5.0) arArmed = true }
        if (dist > 7.0) meetDone = false
        if (arAt >= 0) {
            val since = tickNo - arAt
            if (oppHit) { arHits++; arAt = -1; event("anti-rush rod landed") }   // the rod-hit rush takes over
            else if (since >= 4 && closing < 0.05 && dist > 3.5) { arBaits++; arAt = -1; event("baited: stop anti-rush on them") }
            else if (since >= 9 || dist < 3.6) {
                // missed: the plan decides what's next (no blind sprint in during the opener)
                arAt = -1
                if (Plan.phase != Plan.Phase.OPENER) rushTicks = 8
                event("anti-rush missed")
            }
        }
        val oppItem = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        val misses = arTries - arHits - arBaits
        val readsUs = arBaits >= 2 || (misses >= 3 && arHits == 0)    // this player dodges/baits it: leave it
        if (arArmed && arAt < 0 && !readsUs && opp.isSprinting && oppItem.contains("sword") && opp.fishEntity == null &&
            opp.hurtTime == 0 && theirLat < 0.12 && closing >= Tune.p("ar_close") && !RodState.busy() && !Plan.eating() &&
            !Mouse.isUsingProjectile() && !rushing()) {
            // the rod round trip (switch, cast, swap back) is ~6 ticks: cast while they're still that far out of reach
            // (what we see of them is ~ping old: they're really that much further along)
            val castMin = 3.0 + Ping.extra() + closing * (6.0 + Ping.ticks())
            if (dist in castMin..minOf(castMin + Tune.p("ar_window"), 8.5)) {
                arArmed = false
                if (Math.random() < Tune.p("ar_use")) {
                    Plan.forceRod(); (DuckDueller.bot as? Rod)?.useRod()
                    arAt = tickNo; arTries++; arCloseAtCast = closing
                    // small sidestep while casting: off the line they're running down
                    if (dodgeTicks == 0) { dodgeDir = if (Math.random() < 0.5) -1 else 1; dodgeTicks = 4 }
                    event("anti-rush rod")
                }
            }
        }

        // ---- combo escape
        if (oppHit) hitsInARow = 0
        if (selfHit) hitsInARow++
        // Being comboed (2nd hit in a row up close from a sword): break it right away - hard strafing, blocking,
        // hit back when they're in range. Replaces "turn and fight", which averaged -2.1 hp (report 19-12 17:16).
        if (selfHit && Tune.i("cbreak") == 1 && hitsInARow >= Tune.i("cbreak_hits") && dist < 5.0 &&
            opp.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true) {
            (DuckDueller.bot as? best.spaghetcodes.duckdueller.bot.bots.Classic)?.comboBreak(Tune.i("cbreak_ticks"))
            event("comboed ($hitsInARow in a row) - strafe out, block, hit back")
        }
        val need = Tune.i("escape_hits")
        if (need in 2..5 && hitsInARow >= need && dist in 2.5..7.0 && !Plan.eating() && !RodState.busy() && !Mouse.isUsingProjectile()) {
            Plan.forceRod(); (DuckDueller.bot as? Rod)?.useRod()
            hitsInARow = 0
            // the rod floor refuses this rod inside 6 at a facing sword; backing off slowly then ate the rest of the
            // combo (05:54-05:55 logs). Can't rod -> turn and fight: under 3 we win the trades.
            if (!RodState.busy() && Tune.i("escape_commit") == 1) Plan.comboCommit()
            else if (RodState.busy()) event("combo escape rod")
        }

        // ---- their rod got us: don't walk into the follow-up. Out of their line, and rod them back as they come in
        // while they're still switching off the rod
        if (selfHit && dist > 3.3 && (oppHeld.contains("fishing") || theirHook?.caughtEntity === p)) {
            roddedTicks = 14; rodBackDone = false
            Plan.theirRodLanded()
            val now = System.currentTimeMillis()
            theirRodHits.addLast(now); while (theirRodHits.isNotEmpty() && now - theirRodHits.first() > 5000) theirRodHits.removeFirst()
            if (dodgeTicks == 0) { dodgeDir = if (Math.random() < 0.5) -1 else 1; dodgeTicks = 8 }
            // Rodded from range: stopping and strafing on the spot left us in their rod range, and each rod knocked us
            // further back - rod after rod into a corner (user, 06:14; the logs: 4-8 of their rods in 6 s while we
            // only pressed A/D at 6-11 blocks). A rodder can't rod someone on top of them: close the gap, diagonally.
            if (Tune.i("rod_push") == 1 && dist >= Tune.p("rod_push_min") && theirRodHits.size >= Tune.i("rod_push_after")) {
                rushTicks = Tune.i("rod_push_ticks"); rushFromRod = false
                event("rodded from %.1f (%d in 5s) - close the gap".format(java.util.Locale.ROOT, dist, theirRodHits.size))
            } else {
                Plan.hold(6)
                event("rodded - out of their line")
            }
        }
        if (roddedTicks > 0) {
            roddedTicks--
            if (!rodBackDone && closing > 0.08 && dist in (3.6 + Ping.extra())..6.5 && oppHeld.contains("fishing") &&
                !RodState.busy() && !Mouse.isUsingProjectile() && !Plan.eating() && !rushing()) {
                rodBackDone = true
                Plan.forceRod(); (DuckDueller.bot as? Rod)?.useRod()
                event("rod back")
            }
        }
        // ---- a rush with no anti-rush rod on it: standing to "meet" it lost (they reach us on our screen well before
        // we reach them). Step in diagonally off their line, sprinting and swinging, as they get to their reach.
        val meetD = Plan.danger()
        if (!meetDone && arAt < 0 && opp.isSprinting && oppHeld.contains("sword") && closing >= Tune.p("ar_close") * 0.8 &&
            dist in (meetD - 0.6)..(meetD + 0.6) && !rushing() && Plan.phase == Plan.Phase.OPENER &&
            (Tune.i("commit_fresh_only") == 0 || Plan.rodFresh())) {
            meetDone = true
            if (dodgeTicks == 0) { dodgeDir = if (Math.random() < 0.5) -1 else 1; dodgeTicks = 4 }
            rushTicks = 10; rushFromRod = false
            event("meet the rush: step in")
        }

        // ---- rod dodge
        if (dodgeTicks > 0) { dodgeTicks--; if (dodgeTicks == 0) dodgeDir = 0 }
        val mode = Tune.i("rod_dodge")
        // the logs: the hook-sighting dodge started ~100 ms before their rod hit (205 of 428 dodges still got rodded) -
        // by the time we see the hook it's already landed on their side. Go earlier: the moment they pull the rod
        // out facing us in rod range, reverse our strafe (they lead their aim the way we're moving).
        val oppRodNow = oppHeld.contains("fishing")
        if (mode != 0 && Tune.i("dodge_on_switch") == 1 && oppRodNow && !oppHadRod && dist in 2.8..9.0 && dodgeTicks == 0) {
            val ox = p.posX - opp.posX; val oz = p.posZ - opp.posZ
            val facing = -Math.sin(Math.toRadians(opp.rotationYawHead.toDouble())) * ox + Math.cos(Math.toRadians(opp.rotationYawHead.toDouble())) * oz
            if (facing / Math.max(dist.toDouble(), 0.1) > 0.85) {
                val yaw = Math.toRadians(p.rotationYaw.toDouble())
                val mySide = (p.posX - p.lastTickPosX) * -Math.cos(yaw) + (p.posZ - p.lastTickPosZ) * -Math.sin(yaw)  // + = moving right
                dodgeDir = when { mySide > 0.03 -> -1; mySide < -0.03 -> 1; else -> if (Math.random() < 0.5) -1 else 1 }
                dodgeTicks = Tune.i("dodge_ticks") + 2
                event("their rod out - cut the strafe")
            }
        }
        oppHadRod = oppRodNow
        if (mode != 0 && dodgeTicks == 0) {
            for (e in DuckDueller.mc.theWorld.loadedEntityList) {
                if (e !is EntityFishHook || e.angler !== opp || e.entityId in dodged) continue
                val hx = p.posX - e.posX; val hz = p.posZ - e.posZ
                val hd = Math.sqrt(hx * hx + hz * hz)
                val speed = Math.sqrt(e.motionX * e.motionX + e.motionZ * e.motionZ)
                if (hd > Tune.p("dodge_range") || hd < 1.0 || speed < 0.2) continue
                // coming at us: heading within a narrow cone of our position
                val cos = (e.motionX * hx + e.motionZ * hz) / (speed * hd)
                if (cos < Tune.p("dodge_cone")) continue
                dodged.add(e.entityId)
                if (dodged.size > 64) dodged.clear()
                // step to the side the hook is less on (cross product sign tells which side of its line we're on)
                val s = Math.signum(e.motionX * hz - e.motionZ * hx).let { if (it == 0.0) 1.0 else it }
                val nx = -e.motionZ * s; val nz = e.motionX * s           // away from the hook's line, on our side
                // our facing decides which key is which side (D = right = (-cos yaw, -sin yaw))
                val yaw = Math.toRadians(p.rotationYaw.toDouble())
                val sideDot = nx * -Math.cos(yaw) + nz * -Math.sin(yaw)
                if (mode == 1 || mode == 3) { dodgeDir = if (sideDot > 0) 1 else -1; dodgeTicks = Tune.i("dodge_ticks") }
                if ((mode == 2 || mode == 3) && p.onGround) Movement.singleJump(120)
                event("dodge rod")
                break
            }
        }

        // ---- the fight cycle (opener / entry / fight / reset)
        Plan.tick(p, opp, dist, closing, oppHit, selfHit, rushing() && rushFromRod)
        // they walked in without us having landed anything: the plan asks for a rod instead of a step-in
        if (Plan.takeRodRequest() && !RodState.busy() && !Mouse.isUsingProjectile() && !rushing()) {
            Plan.forceRod(); (DuckDueller.bot as? Rod)?.useRod()
        }

        // ---- HUD text
        val r = Tactics.recorded
        if (r[0] >= 0 || r[4] >= 0) {
            val parts = ArrayList<String>()
            if (r[0] >= 0) parts.add(MOVES[r[0]])
            if (r[1] >= 0) parts.add(HITS[r[1]])
            if (r[2] > 0) parts.add(JUMPS[r[2]])
            if (r[3] == 1) parts.add("hold fire")
            if (r[4] >= 0) parts.add(ITEMS[r[4]])
            hudLine = parts.joinToString(", ") + (if (Tactics.recordedExplore == 1) " (trying)" else "") +
                "  rod lands ~${Math.round(rodChance(lastLateral) * 100)}%"
        }
    }

    /** -1 = strafe left, 1 = right, 0 = no dodge right now (Classic adds it to its strafe choice). */
    fun dodge(): Int = dodgeDir
}
