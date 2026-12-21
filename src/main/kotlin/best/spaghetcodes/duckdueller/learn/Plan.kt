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
    @Volatile private var lastTickAt = 0L
    /** the plan steers (opener / entry / reset); learned movement only gets the keys in the sword fight */
    fun steering() = System.currentTimeMillis() - lastTickAt < 500 && phase != Phase.FIGHT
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
    private var sinceTheirHit = 99
    // their rod: was it out last tick, and did it get us
    private var theirHookOut = false
    private var offSwordTicks = 0
    private var turnedTicks = 0
    private var pokeTicks = ArrayList<Int>()
    private var spaceTicks = 0
    @Volatile private var spacingNow = false
    private var theirRodMissed = false
    // ---- their real reach, as WE see it: the distance on our screen they hit us from with the sword (our delay +
    // theirs + interpolation make it far more than 3). Kept per match (75th percentile of their hits), leaning on the
    // session's value until there are a few. Everything that decides "how close is safe" uses this.
    private val reachHits = ArrayList<Double>()
    private var sessionReach = 4.2
    @Volatile private var reachNow = 4.2
    private var reachNoted = 0.0
    private var reachLoadedFor: String? = null
    private var reachPrior = 4.2                       // this player's saved reach, else the overall one
    private val reachFile get() = java.io.File(Learn.dir, "reach.txt")
    // reach cheat suspicion: they keep hitting from far away while standing or backing off (lag can't explain that)
    private var cheatPts = 0
    @Volatile var suspect = false; private set
    // good moments to rod (the hook lands when their path is predictable)
    private var oppWasAir = false
    private var landedAgo = 99
    private var theirCastAgo = 99
    private var whiffAgo = 99
    @Volatile private var oppLateral = 0.0
    @Volatile var forcedRodUntil = 0L                 // anti-rush / rod-back / combo-escape: don't cancel those
    @Volatile private var lastOppItem = ""
    @Volatile private var wallBehind = false
    private var holdTicks = 0                          // don't walk forward (rodded / meeting a rush)
    @Volatile private var lastClosing = 0.0
    @Volatile private var lastOppSword = false
    // rod rhythm stats this match (for report.txt vs the clips: ~2.3 rods/s, ~45% of the time on the rod)
    private var nearTicks = 0
    private var rodTicks = 0
    private var nearCasts = 0
    // ---- who is this: rusher / rodder / bower, from what they do (this match + remembered per name, fading)
    @Volatile var style = "unknown"; private set
    private var rushPts = 0.0; private var rodPts = 0.0; private var bowPts = 0.0
    private var styleName: String? = null
    private var rushArmed = true
    private var wasDrawing = false
    private val stylesFile get() = java.io.File(Learn.dir, "opp-styles.txt")
    // ---- edges
    @Volatile var edgeBehindUs = false; private set
    private var oppEdge: DoubleArray? = null       // direction from them toward a drop, if one is close
    private var edgeSideNow = 0
    private var edgePrio = 0
    private var wallSide = 0

    // ---- learning which entries pay: every exchange is scored (their HP lost - ours, from the entry until we're
    // apart again), per kind of opening and jump-crit vs ground entry. Saved across restarts (old results fade), and
    // per opponent this match. An opening that keeps losing stops counting as one; the crit stops if it loses to
    // ground entries.
    private class Score { var sum = 0.0; var n = 0.0; fun mean() = if (n > 0) sum / n else 0.0
        fun add(v: Double) { sum = sum * 0.97 + v; n = n * 0.97 + 1 } }
    private val entryScores = HashMap<String, Score>()
    private val matchEntryLosses = HashMap<String, Int>()
    private var entryReason: String? = null
    private var entryCrit = false
    private var entryMyHp = 0f
    private var entryOppHp = 0f
    private var scoresLoaded = false
    private val scoresFile get() = java.io.File(Learn.dir, "entry-scores.txt")
    // HP lost / taken per phase this match (written to plan-stats.csv for the trainer)
    private val takenBy = DoubleArray(4)
    private val dealtBy = DoubleArray(4)
    private var lastMyHp = -1f
    private var lastOppHp = -1f
    private var lastGap = 0L
    var critTries = 0; private set
    var critHits = 0; private set
    private var fcTries = 0
    private var fcPunished = 0
    private var fightCrit = false

    // ---- openings: how long they can't hit back vs how long we need to get there (lengths measured in play,
    // averaged over everyone, kept in openings.txt)
    private val openFile get() = java.io.File(Learn.dir, "openings.txt")
    private val openLen = HashMap<String, Double>()
    private var openLoaded = false
    private var oppRodTicks = 0
    private var lastOffSwordTicks = 0; private var lastTurnedTicks = 0
    private var openNoted = HashSet<String>()
    @Volatile private var selfOpen = false
    @Volatile private var coverNow = false            // we're the open one: rod out, in the air, flinching
    private fun loadOpen() {
        if (openLoaded) return
        openLoaded = true
        openLen.putAll(mapOf("their rod" to 8.0, "off the sword" to 10.0, "turned" to 5.0))
        try { if (openFile.exists()) openFile.readLines().forEach { l -> val t = l.split("\t"); if (t.size == 2) t[1].toDoubleOrNull()?.let { openLen[t[0]] = it } } } catch (e: Exception) { }
    }
    private fun learnOpen(kind: String, len: Int) {
        if (len < 2 || len > 60) return
        loadOpen()
        openLen[kind] = (openLen[kind] ?: len.toDouble()) * 0.85 + len * 0.15
        try { openFile.parentFile?.mkdirs(); openFile.writeText(openLen.entries.joinToString("\n") { "${it.key}\t${"%.2f".format(java.util.Locale.ROOT, it.value)}" }) } catch (e: Exception) { }
    }
    /** ticks we need to land a hit from here: walk the gap to our swing range (+ our delay seeing it) */
    private fun arriveTicks(dist: Double) = Math.ceil(maxOf(0.0, dist - Tune.p("swing_dist")) / 0.28) + Ping.ticks() + 1
    /** the best opening right now that we can reach in time: (kind, ticks left, ticks to get there), or null */
    private fun openingNow(opp: EntityPlayer, dist: Double, oppItem: String): Triple<String, Double, Double>? {
        loadOpen()
        val c = ArrayList<Pair<String, Double>>()
        if (oppItem.contains("fishing")) c.add("their rod" to (openLen["their rod"] ?: 8.0) - oppRodTicks)
        if (offSwordTicks > 0 && !oppItem.contains("fishing")) c.add("off the sword" to (openLen["off the sword"] ?: 10.0) - offSwordTicks)
        if (turnedTicks > 0) c.add("turned" to (openLen["turned"] ?: 5.0) - turnedTicks)
        if (opp.hurtTime >= 6) c.add("knocked back" to (opp.hurtTime - 4).toDouble())
        if (oppSwingAgo in 1..2 && dist > 3.3) c.add("whiffed" to (3 - oppSwingAgo).toDouble())
        if (!opp.onGround && opp.motionY < -0.1 && lastClosing < 0.0) c.add("in the air" to 2.0)
        if (c.isEmpty()) { openNoted.clear(); return null }
        val arrive = arriveTicks(dist)
        // (learned lengths are capped: one read 29 ticks and walked in from 9.4 blocks)
        val best = c.map { it.first to minOf(it.second, Tune.p("open_len_cap")) }.maxByOrNull { it.second }!!
        // sword openings only from close: walking 6+ blocks into someone gives them all the time to turn round
        // (what we see is half our delay old and our keys get there half our delay late - arriveTicks has both)
        val swordOk = dist <= Tune.p("open_max") || Tune.i("open_cap") == 0
        if (swordOk && best.second >= arrive + Tune.p("open_margin")) return Triple(best.first, best.second, arrive)
        // too far for the sword but the rod gets there in time: take it with the rod (rod advantage first, the clips)
        if (Tune.i("open_rod") == 1 && dist <= Tune.p("rod_max") && dist >= 3.0 && !oppItem.contains("bow")) {
            val rodT = 3.0 + Mouse.hookTicks(dist) + Ping.ticks()
            if (best.second >= rodT - 2.0 && requestRod("opening: %s at %.1f - too far for the sword, rod it".format(java.util.Locale.ROOT, best.first, dist))) return null
        }
        if (openNoted.add(best.first) && dist < 8.0)
            Extras.note("opening: %s, %.0f ticks vs %.0f to get there - too far, skip".format(java.util.Locale.ROOT, best.first, best.second, arrive))
        return null
    }

    fun reset() {
        phase = Phase.OPENER; mode = "even"; rods = 0; since = 0; taken = 0; farTicks = 0; oppSwingAgo = 99; rodScore = 0.0; rodRequested = false
        critJumpAt = -1; tickNo = 0; critTries = 0; critHits = 0; Mouse.critHold = false; fcTries = 0; fcPunished = 0; fightCrit = false
        dealt = 0; holdSince = -1; eatingUntil = 0L; lastGap = 0L
        sinceTheirHit = 99; entryReason = null; matchEntryLosses.clear()
        theirHookOut = false; theirRodMissed = false; offSwordTicks = 0; turnedTicks = 0; pokeTicks.clear(); spaceTicks = 0; spacingNow = false; counterTicks = 0; meetTicks = 0; noPressUntil = 0L; tapTicks = 0; spaceRun = 0; noRodTopNow = Tune.p("norod_top").coerceAtMost(6.4); nearTicks = 0; rodTicks = 0; nearCasts = 0
        holdTicks = 0; lastClosing = 0.0; lastOppSword = false
        saveReach()
        reachHits.clear(); reachNow = sessionReach; reachNoted = 0.0; reachLoadedFor = null; reachPrior = sessionReach
        cheatPts = 0; suspect = false; noRodUntil = 0L; pendingEntry = null; pendingGo = false; ourRodLandedTick = -999; stance = "hold"; initiative = 0.0; momentTicks = 0; oppRodTicks = 0; lastOffSwordTicks = 0; lastTurnedTicks = 0; openNoted.clear(); coverNow = false; missStreak = 0; notClosingTicks = 0; swordIdle = 0; commitBack = 0; oppWasAir = false; landedAgo = 99; theirCastAgo = 99; whiffAgo = 99; wallBehind = false
        saveStyle(); style = "unknown"; rushPts = 0.0; rodPts = 0.0; bowPts = 0.0; styleName = null; rushArmed = true; wasDrawing = false
        edgeBehindUs = false; oppEdge = null; edgeSideNow = 0; edgePrio = 0; lastDist = 99.0
        java.util.Arrays.fill(takenBy, 0.0); java.util.Arrays.fill(dealtBy, 0.0); lastMyHp = -1f; lastOppHp = -1f
    }

    private fun loadScores() {
        if (scoresLoaded) return
        scoresLoaded = true
        try {
            scoresFile.readLines().forEach { l ->
                val s = l.split("\t"); if (s.size == 3) entryScores[s[0]] = Score().also { it.sum = s[1].toDouble(); it.n = s[2].toDouble() }
            }
        } catch (e: Exception) { }
    }

    private fun saveScores() {
        try { scoresFile.parentFile?.mkdirs(); scoresFile.writeText(entryScores.entries.joinToString("\n") { "${it.key}\t${it.value.sum}\t${it.value.n}" }) } catch (e: Exception) { }
    }

    private fun score(k: String) = entryScores.getOrPut(k) { Score() }

    /** Is this kind of opening still worth going in on? (learned; the rod landing always is) */
    private fun openingOk(reason: String): Boolean {
        loadScores()
        if (reason == "rod landed") return true
        if ((matchEntryLosses[reason] ?: 0) >= 2) return false            // lost twice on it vs this player
        val s = score("open:$reason")
        return s.n < 6 || s.mean() > -1.0
    }

    /** jump crit entries vs ground entries: keep jumping only while it isn't clearly worse */
    private fun critOk(): Boolean {
        loadScores()
        val c = score("crit"); val g = score("ground")
        return c.n < 6 || g.n < 6 || c.mean() >= g.mean() - 1.0
    }

    private fun closeExchange(myHp: Float, oppHp: Float) {
        val r = entryReason ?: return
        entryReason = null
        val v = (entryOppHp - oppHp) - (entryMyHp - myHp).toDouble()
        score("open:$r").add(v)
        score(if (entryCrit) "crit" else "ground").add(v)
        if (v < 0) matchEntryLosses[r] = (matchEntryLosses[r] ?: 0) + 1
        Extras.note("exchange ($r${if (entryCrit) ", crit" else ""}): ${if (v >= 0) "+" else ""}${"%.0f".format(java.util.Locale.ROOT, v)} hp")
        saveScores()
    }

    /** end of the match: one line for the trainer (where the HP went) */
    fun matchEnd(won: Boolean?, model: String = "") {
        if (lastMyHp < 0) return   // not a classic match with the plan running
        // last seen health (at the end the player may already be respawned)
        if (lastMyHp >= 0 && lastOppHp >= 0) closeExchange(if (won == false) 0f else lastMyHp, if (won == true) 0f else lastOppHp)
        saveStyle()
        val line = "%d,%s,%s,%d,%d,%d,%d,%d,%d,%s\n".format(java.util.Locale.ROOT, System.currentTimeMillis() / 1000,
            when (won) { true -> "1"; false -> "0"; null -> "" },
            (0 until 4).joinToString(",") { "%.0f,%.0f".format(java.util.Locale.ROOT, takenBy[it], dealtBy[it]) },
            critTries, critHits, best.spaghetcodes.duckdueller.bot.features.BowBrain.arrowsSeen,
            nearCasts, nearTicks, rodTicks, model.replace(",", ";"))
        try {
            val f = java.io.File(Learn.dir, "plan-stats.csv")
            if (!f.exists()) f.writeText("time,won,opener_taken,opener_dealt,entry_taken,entry_dealt,fight_taken,fight_dealt,reset_taken,reset_dealt,crit_tries,crit_hits,arrows_dodged,rods_near,near_ticks,rod_ticks,model\n")
            f.appendText(line)
        } catch (e: Exception) { }
    }

    /** go in on an opening, if this kind still pays */
    /** stop backing and go into them now (no rod-first: they're already in their range) */
    private fun meet(why: String, p: EntityPlayer, opp: EntityPlayer) {
        val d = Math.hypot(opp.posX - p.posX, opp.posZ - p.posZ)
        if (d > Tune.p("meet_max") && lastClosing < 0.25) return
        meetTicks = 10; spacingNow = false
        if (phase == Phase.OPENER || phase == Phase.RESET) {
            pendingEntry = null
            go(Phase.ENTRY, why)
            entryReason = why; entryCrit = false; entryMyHp = p.health; entryOppHp = opp.health
        } else Extras.note(why)
    }
    private fun enter(why: String, p: EntityPlayer, opp: EntityPlayer) {
        if (!openingOk(why)) return
        // rod first, sword second (the clips) - but only when there's time: our rod round trip (switch, cast, hook
        // flight, our delay, back to the sword) vs how long until they're in their reach. No time: sword now, trade.
        // Straight in on our rod / hit just landing (that's already the opener) or from too close to rod.
        val d = Math.hypot(opp.posX - p.posX, opp.posZ - p.posZ)
        val rodBased = why == "rod landed" || why.contains("knocked back") || tickNo - ourRodLandedTick <= 20
        if (Tune.i("rod_first") == 1 && !rodBased && d >= 3.6 && d <= Tune.p("rod_max") && !eating()) {
            val rodNeeds = 6.0 + Mouse.hookTicks(d) + Ping.ticks()
            val theyNeed = if (lastClosing > 0.02) maxOf(0.0, d - danger()) / lastClosing else 99.0
            if (theyNeed >= rodNeeds + Tune.p("rod_first_margin")) {
                if (floorBlock(d)) { /* can't rod from here: straight in */ } else if (pendingEntry == null || tickNo - pendingAt > 30) {
                    if (requestRod("rod first (%s) - %s until they reach, rod needs %.0f".format(java.util.Locale.ROOT, why,
                            if (theyNeed >= 99.0) "not coming" else "%.0f".format(java.util.Locale.ROOT, theyNeed), rodNeeds))) {
                        pendingEntry = why; pendingAt = tickNo
                    }
                }
                if (!floorBlock(d)) return
            }
            Extras.note("no time to rod (%.0f vs %.0f) - sword, trade (%s)".format(java.util.Locale.ROOT, theyNeed, rodNeeds, why))
        }
        // too far to get there before it's gone (their turn / flinch / switch lasts a few ticks, the walk takes
        // longer with our delay): stay and keep rodding. Turned-away and low are the long-lasting ones.
        if (!rodBased && d > Tune.p("enter_max") && why != "they turned" && why != "they're low" && why != "in their range - commit") {
            if (tickNo - farNoteAt > 20) { farNoteAt = tickNo; Extras.note("%s - too far (%.1f) to get there in time, stay".format(java.util.Locale.ROOT, why, d)) }
            return
        }
        pendingEntry = null
        go(Phase.ENTRY, why)
        entryReason = why; entryCrit = false; entryMyHp = p.health; entryOppHp = opp.health
    }
    private var farNoteAt = -100

    private var ourRodLandedTick = -999
    private var pendingEntry: String? = null
    private var pendingAt = -999
    @Volatile private var pendingGo = false
    private fun go(p: Phase, why: String) {
        if (phase == p) return
        phase = p; since = 0; farTicks = 0
        if (p == Phase.OPENER) {
            rods = 0; holdSince = -1; openerAt = System.currentTimeMillis(); spaceTicks = 0
            val me = best.spaghetcodes.duckdueller.DuckDueller.mc.thePlayer
            if (me != null && lastOppHp >= 0) closeExchange(me.health, lastOppHp)
        }
        if (p != Phase.ENTRY) endCrit()
        Extras.note("${p.name.lowercase()}: $why")
    }

    /** every rod we throw (any reason) */
    fun onCast() { if (phase == Phase.OPENER || phase == Phase.RESET) rods++; if (lastDist < 9.0) nearCasts++ }

    /** -1 strafe left / 1 right / 0 none: away from a drop behind us, or around them so our hits push them off */
    fun edgeSide() = edgeSideNow
    fun edgePriority() = edgePrio

    // nothing is remembered per player any more (players rarely come back): each match reads their style fresh
    private fun loadStyle(name: String) { styleName = name }
    private fun saveStyle() { }

    // (the rusher / rodder / bower read was removed: it didn't help. style stays "unknown")
    @Suppress("UNUSED_PARAMETER")
    private fun updateStyle(p: EntityPlayer, opp: EntityPlayer, dist: Double, closing: Double, oppItem: String) { }

    private fun solid(x: Double, y: Double, z: Double): Boolean {
        val w = best.spaghetcodes.duckdueller.DuckDueller.mc.theWorld ?: return false
        val b = net.minecraft.util.BlockPos(x, y, z)
        return !w.isAirBlock(b) && w.getBlockState(b).block.material.blocksMovement()
    }

    private fun drop(x: Double, y: Double, z: Double): Boolean {
        val w = best.spaghetcodes.duckdueller.DuckDueller.mc.theWorld ?: return false
        val b = net.minecraft.util.BlockPos(x, y - 0.5, z)
        for (d in 0..4) if (!w.isAirBlock(b.down(d))) return false
        return true
    }

    /** a block at body height somewhere along (dx,dz) out to r blocks */
    /** blocks to the world border from (x, z): below 0 = outside it (taking damage). Huge when there is none. */
    private fun borderDist(x: Double, z: Double): Double {
        val w = best.spaghetcodes.duckdueller.DuckDueller.mc.theWorld ?: return 1e9
        val b = w.worldBorder
        if (b.diameter > 1.0e6) return 1e9
        val half = b.diameter / 2.0
        return minOf(half - Math.abs(x - b.centerX), half - Math.abs(z - b.centerZ))
    }
    private var borderNoted = 0L

    private fun wallAt(p: EntityPlayer, dx: Double, dz: Double, r: Double): Boolean {
        val l = Math.hypot(dx, dz); if (l < 1e-6) return false
        var s = 0.6
        while (s <= r) {
            val x = p.posX + dx / l * s; val z = p.posZ + dz / l * s
            if (solid(x, p.posY + 0.5, z) || solid(x, p.posY + 1.5, z)) return true
            if (Tune.i("border_aware") == 1 && borderDist(x, z) < Tune.p("border_margin")) return true
            s += 0.5
        }
        return false
    }

    private fun updateEdges(p: EntityPlayer, opp: EntityPlayer, ux: Double, uz: Double, dist: Double) {
        edgeSideNow = 0; edgePrio = 0
        // a drop right behind us (the way their hits push us)?
        edgeBehindUs = p.onGround && (drop(p.posX - ux * 1.5, p.posY, p.posZ - uz * 1.5) || drop(p.posX - ux * 2.5, p.posY, p.posZ - uz * 2.5))
        val yaw = Math.toRadians(p.rotationYaw.toDouble())
        val rx = -Math.cos(yaw); val rz = -Math.sin(yaw)               // D = right
        if (edgeBehindUs && dist < 8.0) {
            // step sideways toward the side with ground under it, so their knockback runs along the edge, not off it
            val rightOk = !drop(p.posX + rx * 1.5 - ux * 1.5, p.posY, p.posZ + rz * 1.5 - uz * 1.5)
            val leftOk = !drop(p.posX - rx * 1.5 - ux * 1.5, p.posY, p.posZ - rz * 1.5 - uz * 1.5)
            edgeSideNow = if (rightOk && !leftOk) 1 else if (leftOk && !rightOk) -1 else 0
            edgePrio = 14
            return
        }
        // a wall behind us: don't freeze or back into it (pinned = comboed). Slide along it to the open side, so we
        // get out of the corner and the next exchanges turn them toward the wall instead.
        // the world border: rodded into it again and again until it killed us (user, 06:10). Near it, always work our
        // way back toward the middle - sideways round them, so their rods and hits stop pushing us further out.
        val bHere = if (Tune.i("border_aware") == 1) borderDist(p.posX, p.posZ) else 1e9
        val nearBorder = bHere < Tune.p("border_escape")
        if (nearBorder && System.currentTimeMillis() - borderNoted > 2000) {
            borderNoted = System.currentTimeMillis()
            Extras.note(if (bHere < 0) "outside the border (%.1f) - get back in".format(java.util.Locale.ROOT, -bHere)
                else "border %.1f away - work back to the middle".format(java.util.Locale.ROOT, bHere))
        }
        if (Tune.i("wall_slide") == 1 && (wallBehind && dist < 8.0 || nearBorder && dist < 16.0)) {
            val r = Tune.p("wall_look_dist")
            val rightOpen = !wallAt(p, rx, rz, 1.5) && !wallAt(p, rx - ux, rz - uz, r * 0.7)
            val leftOpen = !wallAt(p, -rx, -rz, 1.5) && !wallAt(p, -rx - ux, -rz - uz, r * 0.7)
            // both open (or both shut) by the border: the side that leads further from it
            val towardMiddle = if (borderDist(p.posX + rx * 2, p.posZ + rz * 2) >= borderDist(p.posX - rx * 2, p.posZ - rz * 2)) 1 else -1
            edgeSideNow = if (rightOpen && !leftOpen) 1 else if (leftOpen && !rightOpen) -1
                else if (nearBorder) towardMiddle
                else if (wallSide != 0) wallSide else if (Math.random() < 0.5) 1 else -1
            if (wallSide == 0) Extras.note("wall behind - slide out ${if (edgeSideNow > 0) "right" else "left"}")
            wallSide = edgeSideNow
            edgePrio = if (bHere < 1.0) 18 else Tune.i("wall_slide_prio")
            return
        }
        wallSide = 0
        // a drop near them: get round to the side opposite it, so our knockback sends them over
        oppEdge = null
        if (Tune.i("edge_push") != 1 || !opp.onGround || dist > 8.0) return
        var best: DoubleArray? = null; var bestD = 99.0
        for (i in 0 until 8) {
            val a = i * Math.PI / 4
            val ex = Math.cos(a); val ez = Math.sin(a)
            for (r in intArrayOf(2, 3)) {
                if (drop(opp.posX + ex * r, opp.posY, opp.posZ + ez * r)) { if (r < bestD) { bestD = r.toDouble(); best = doubleArrayOf(ex, ez) }; break }
            }
        }
        oppEdge = best
        val e = best ?: return
        // where we want to stand: on the far side of them from the drop
        val tx = opp.posX - e[0] * dist; val tz = opp.posZ - e[1] * dist
        val mx = tx - p.posX; val mz = tz - p.posZ
        if (mx * mx + mz * mz < 1.0) return
        edgeSideNow = if (mx * rx + mz * rz > 0) 1 else -1
        edgePrio = 7
    }

    /** OPENER: don't walk in past the holding distance (they can come to us). Also any phase for a moment after their
     *  rod got us or while meeting a rush (Extras asks for it with hold()). */
    /** our hook is still in the air: don't walk in on a rod that may miss (strafe/hold until we know) */
    fun hookWait() = Tune.i("hook_wait") == 1 && (phase == Phase.OPENER || phase == Phase.RESET) && RodState.inFlight()
    /** "orig_approach": the original bot's approach - outside the sword fight, against a sword, always walk in (no
     * holding, spacing or backing off) and rod only at its two distances. Everything from contact on is unchanged. */
    fun origApproach() = Tune.i("orig_approach") == 1 && phase != Phase.FIGHT && lastOppSword
    fun origRodBand(d: Double) = Tune.i("orig_rod_bands") == 0 || d in Tune.p("orig_rod_lo")..Tune.p("orig_rod_hi") || d in 8.8..9.8
    fun holdOff(dist: Float) = !origApproach() && ((rushHold > 0 && dist >= 4.0f) || !following() && (hookWait() || (holdTicks > 0 && dist >= 2.8f) || phase == Phase.OPENER && dist >= 3.6f && !edgeBehindUs &&
        dist < (if (stance == "press") pressDist() else holdDist() + (if (mode == "careful") 1.0 else 0.0) + (if (style == "rusher") 0.5 else 0.0))))
    /** pressing: walk them down to just outside their reach (rods keep going), never into sword range without an opening */
    private fun pressDist() = maxOf(noRodTop() + 0.2, danger() + 0.4, 4.6)
    /** hold (default) / press (ahead) / give (behind): how it moves when nothing has opened up */
    @Volatile var stance = "hold"; private set
    /** short-term momentum: + our rods/hits land, they miss; - theirs land, we miss (a close miss most). Fades to 0 */
    @Volatile var initiative = 0.0; private set
    private var momentTicks = 0                     // giving a step of ground for a moment after a close miss
    private var lastMissDist = 99.0
    fun bumpInit(v: Double) { initiative = (initiative + v).coerceIn(-3.0, 3.0) }
    fun hold(ticks: Int) { holdTicks = maxOf(holdTicks, ticks) }
    /** a sword exchange is on up close (someone swung or got hit in the last second): no rods in here */
    fun closeExchange(dist: Double) = Tune.i("close_norod") == 1 && dist < Tune.p("close_norod_dist") &&
        (sinceOurHit < 20 || sinceTheirHit < 20 || oppSwingAgo < 20)
    // ---- follow a landed rod in: from 5-7 blocks the landed rod can't be turned into a hit, so walk up behind it to
    // ~4 and throw the close rod (that one leads into the sword combo). Stops if they hit us.
    @Volatile private var followUntil = 0L
    fun following() = System.currentTimeMillis() < followUntil
    fun followIn(dist: Double): Boolean {
        if (Tune.i("follow_in") != 1 || dist > Tune.p("follow_max") || eating()) return false
        if (Tune.i("follow_vs_rod") != 1 && (lastOppItem.contains("fishing") || theirHookOut)) { Extras.note("rod landed from %.1f - they're on the rod, don't walk into it".format(java.util.Locale.ROOT, dist)); return false }
        followUntil = System.currentTimeMillis() + (if (dist > 5.5) 1200 else 900)
        Extras.note("rod landed from %.1f - follow it in to %.1f, close rod".format(java.util.Locale.ROOT, dist, Tune.p("follow_dist")))
        return true
    }
    /** how far away they can hit us from, on our screen */
    fun theirReach() = reachNow
    /** inside this they can hit us and we can't hit them: never stand or rod here (more room vs a likely reach cheat) */
    fun danger() = reachNow + Tune.p("reach_margin") + (if (suspect) 0.7 else 0.0)

    private fun loadReach(name: String) {
        reachLoadedFor = name
        try {
            val m = reachFile.readLines().mapNotNull { l -> l.split("\t").let { if (it.size == 2) it[0] to it[1].toDouble() else null } }.toMap()
            m["_all"]?.let { sessionReach = it.coerceIn(3.3, Tune.p("reach_cap")) }
            reachPrior = sessionReach.coerceIn(3.3, Tune.p("reach_cap"))      // (not per player: everyone's)
        } catch (e: Exception) { reachPrior = sessionReach }
        if (reachHits.isEmpty()) reachNow = reachPrior
    }

    private fun saveReach() {
        if (reachLoadedFor == null) return
        if (reachHits.size < 3) return
        sessionReach = sessionReach * 0.7 + reachNow * 0.3
        try {
            val m = LinkedHashMap<String, Double>()
            try { reachFile.readLines().forEach { l -> val p = l.split("\t"); if (p.size == 2) m[p[0]] = p[1].toDouble() } } catch (e: Exception) { }
            m.remove("_all")
            reachFile.parentFile?.mkdirs()
            reachFile.writeText("_all\t$sessionReach")
        } catch (e: Exception) { }
    }

    /** a moment the hook is likely to land: their path is predictable (straight line, just landed, just threw their
     *  own rod, just swung and missed) - not mid hard strafe */
    fun goodRodMoment() = oppLateral < 0.10 || landedAgo <= 2 || theirCastAgo <= 3 || whiffAgo <= 3
    /** may a rod that is already on its way out be called off? (not the deliberate ones) */
    fun mayCancelRod() = System.currentTimeMillis() > forcedRodUntil
    fun forceRod() { forcedRodUntil = System.currentTimeMillis() + 700 }
    /** they've stepped inside their reach while our rod is still coming out: back to the sword */
    fun cancelRodNow(dist: Double) = mayCancelRod() && (dist < (if (Tune.i("miss_pause") == 0) Tune.p("rod_cancel_dist") else danger()) ||
        Tune.i("zone_all") == 1 && floorBlock(dist)) && lastClosing > 0.03 && !lastOppItem.contains("bow")
    /** where the opener holds: out of their reach, at least the usual hold distance */
    private fun holdDist(): Double {
        val base = maxOf(Tune.p("opener_hold") + Ping.extra(), danger() + 0.8)
        // lean toward the distance our rods land best from (half way), never into their reach
        val best = Extras.bestRodDist() ?: return base
        return maxOf(danger() + 0.8, (base + best) / 2.0).coerceAtMost(9.5)
    }
    /** RESET: step back out. */
    /** opener spacing: they walk in before anything opened up -> give ground (diagonally, rodding) to keep them at
     *  rod range, for up to ~1.2 s. Never mid-exchange (backing off under a combo only ate hits, per the logs). */
    @Suppress("UNUSED_PARAMETER")
    fun backOff(dist: Float) = spacingNow && !origApproach()
    /** no rods while committing to the entry or while eating - otherwise the clip rhythm keeps going */
    fun rodAllowed(dist: Float = 0f) = (phase != Phase.ENTRY || dist >= maxOf(5.5, danger() + 0.5)) && !eating() &&
        // walking a landed rod in: the next rod comes at ~4 (requested on arrival). From further out (a big rod from
        // 6-8) rods keep going on the way in - press them with rod after rod, don't give the distance back
        !(following() && (Tune.i("press_rods") == 0 || dist < Tune.p("follow_dist") + 1.5)) &&
        // no standing and rodding between the close-rod distance and their reach (they hit us there, with our delay)
        !(Tune.i("no_mid_rod") == 1 && dist > Tune.p("follow_dist") + 0.6 && dist < noRodTop()) &&
        // the logs (04:38 loss): rods started at 3.7-4.3 at someone on the sword who wasn't flying away = held the rod
        // through their swing, 3 times, -6 hp. Under rod_floor only while our hit is carrying them away
        !floorBlock(dist.toDouble()) &&
        // we're the open one (in the air going up, flinching) and they're in reach: cover, no new rod
        !(coverNow && dist < danger()) &&
        // just missed one close and they're on us: sword up for a moment instead of another rod into their swing
        // (only up close, and only while close rods aren't landing - once they land often, full rhythm again)
        !(System.currentTimeMillis() < noRodUntil && dist < 6f && !closeRodsLanding()) &&
        // our close rod just landed: the sword follow-up, not another rod
        !(System.currentTimeMillis() < swordFollowUntil && dist < 6f)
    @Volatile private var noRodUntil = 0L
    private var backOutTicks = 0
    // after a counter-hit on someone chasing our back-out: no new back-out for a moment (else it turns and runs again)
    private var counterTicks = 0
    // top of the no-rod band: where they actually hit us from on our screen (80th percentile of their hits) + a
    // margin; norod_top until there are a few hits. Capped under the 6.5 hold so the hold rhythm keeps going
    @Volatile private var noRodTopNow = 6.0
    fun noRodTop() = maxOf(danger(), noRodTopNow)
    /** inside where they actually hit us from (and above the close follow-in rod): no rod of any kind, unless they're
     *  flying away (our hit's knockback) or on the bow */
    fun bandBlocked(dist: Double) = Tune.i("band_all") == 1 && Tune.i("no_mid_rod") == 1 && !following() &&
        dist > (if (lastOppSword && lastClosing > 0.05) Tune.p("band_low_walk") else Tune.p("follow_dist") + 0.6) &&
        dist < noRodTop() && lastClosing > -0.05 && !lastOppItem.contains("bow")
    private var meetTicks = 0
    @Volatile private var noPressUntil = 0L
    private var tapSide = 1
    private var tapTicks = 0
    @Volatile private var tapNow = 0
    private var spaceRun = 0
    private var spaceRunDist = 0.0
    /** backing out: which side to slide to (-1 left, 1 right, 0 straight back) */
    fun backOutSide() = if (spacingNow && Tune.i("hit_out_diag") == 1) tapNow else 0
    private var notClosingTicks = 0
    private var swordIdle = 0
    private var commitBack = 0
    @Volatile private var swordFollowUntil = 0L
    // ---- room around us (blocks before a wall or a drop): straight back, back-left, back-right (as we face them)
    @Volatile var backRoom = 3.0; private set
    @Volatile private var leftRoom = 3.0
    @Volatile private var rightRoom = 3.0
    private var circleSideNow = 0
    private var circleHeld = 0
    private fun room(p: EntityPlayer, dx: Double, dz: Double): Double {
        var t = 0.5
        while (t <= 3.0) {
            val x = p.posX + dx * t; val z = p.posZ + dz * t
            if (solid(x, p.posY + 0.5, z) || solid(x, p.posY + 1.5, z) || (p.onGround && drop(x, p.posY, z))) return t - 0.5
            t += 0.5
        }
        return 3.0
    }
    /** while backing off: which way to circle (-1 = A, 1 = D, 0 = straight) - toward the open side, so it doesn't get
     *  pinned against a wall or an edge */
    fun circleSide() = circleSideNow
    /** a wall / edge behind and no room to slide either way */
    fun cornered() = backRoom < 2.0 && maxOf(leftRoom, rightRoom) < 1.5
    // ---- out-reached: hit twice lately from beyond our own swing range
    private val outreachTicks = ArrayList<Int>()
    fun outreached() = outreachTicks.size >= 2
    private var outreachNoteAt = -99
    /** close rods land often enough (this opponent / lately) that a miss up close needn't slow the rhythm */
    fun closeRodsLanding() = Extras.rodChance(oppLateral) >= Tune.p("rod_close_ok")
    // ---- rod exchange: our rods that land minus theirs on us (recent ones count more). Behind = keep rodding
    @Volatile var rodScore = 0.0; private set
    fun theirRodLanded() { rodScore = rodScore * 0.85 - 1.0; bumpInit(-1.0); Extras.note("their rod got us (rod score %+.1f)".format(java.util.Locale.ROOT, rodScore)) }
    fun rodAhead() = rodScore >= 0.0
    // ---- someone walks in without us having landed anything: rod them (Extras throws it), don't step in
    @Volatile private var rodRequestAt = 0L
    @Volatile private var rodRequested = false
    fun takeRodRequest(): Boolean { val r = rodRequested; rodRequested = false; return r }
    /** inside rod_floor at someone sword-up, facing us, not flying away from our hit: no rods (they hit us from 4.5-6
     *  on our screen with our delay - the last 10 games: ~8 hp lost per 1 dealt out there, much of it holding the rod) */
    fun floorBlock(d: Double) = d < Tune.p("rod_floor") && lastOppSword && lastClosing > -0.1 && turnedTicks == 0 && sinceOurHit > 8
    private var zoneNoteAt = -99
    private var rushHold = 0
    private var comboCommitTicks = 0
    @Volatile private var comboCommitAsk = false
    /** being comboed and the escape rod is blocked: stop backing off, go in and fight */
    fun comboCommit() { comboCommitAsk = true }
    /** our rod landed a moment ago: they're knocked back and can't swing yet */
    fun rodFresh() = tickNo - ourRodLandedTick <= Tune.i("follow_sword_ticks")
    private fun requestRod(why: String): Boolean {
        if (why.startsWith("opening:") && (RodState.busy() || Mouse.isUsingProjectile())) return false
        val now = System.currentTimeMillis()
        if (now - rodRequestAt < 450 || RodState.busy() || Mouse.isUsingProjectile() || eating() || bandBlocked(lastDist)) return false
        // the rod floor applies to requested rods too (follow-in "close rod", "they walk in - rod them", "sword up - rod"
        // all bypassed it and rodded at 3.8-4.2 into a sword)
        if (floorBlock(lastDist)) return false
        rodRequestAt = now; rodRequested = true; Extras.note(why); return true
    }
    @Volatile private var swordHit = false             // our last hit was a sword hit (not a rod)
    /** our combo is on: our hit was the last one, recently, and they're still close. No rods mid-combo (the clips
     *  rod only once the combo ends) */
    fun comboOn() = sinceOurHit <= Tune.i("combo_ticks") && sinceOurHit < sinceTheirHit && lastDist < Tune.p("combo_rod_dist")
    /** the combo just ended the clip way: our hit carried them out of reach - rod them on the way out, right now */
    fun comboEndRod() = swordHit && sinceOurHit in 1..Tune.i("rw_after_ticks") + 3 && sinceOurHit < sinceTheirHit &&
        lastDist >= Tune.p("combo_rod_dist") && lastDist <= 5.5 && lastClosing < (if (lastDist < Tune.p("rod_floor")) -0.15 else -0.05) && !eating()
    /** a sword exchange is on and we're in sword range: no rhythm rods (they cost hits and the sword aim) */
    fun swordRange(dist: Float) = (phase == Phase.FIGHT || phase == Phase.ENTRY) && dist < 3.6f
    fun ourHitAgo() = sinceOurHit
    /** room to step back (S-tap): no wall and no drop right behind */
    fun canStepBack() = !wallBehind && !edgeBehindUs
    @Volatile private var missStreak = 0
    /** how each of our rods ended (Extras sees it ~6 ticks + our delay after the cast) */
    fun onRodResult(hit: Boolean, dist: Double) {
        if (hit) {
            RodState.castAt = 0L
            missStreak = 0
            bumpInit(1.0)
            ourRodLandedTick = tickNo
            if (pendingEntry != null && tickNo - pendingAt <= 30 && dist <= Tune.p("enter_max")) pendingGo = true
            rodScore = rodScore * 0.85 + 1.0
            // a close rod landed (the clips' rod-into-sword): sword out and go for the combo, no more rods for a moment
            if (dist <= Tune.p("rush_max_dist") + 0.5) { swordFollowUntil = System.currentTimeMillis() + Tune.i("rod_follow_ms"); Extras.note("close rod landed - sword, combo") }
            return
        }
        RodState.castAt = 0L
        if (dist < 7.5 && Tune.i("miss_pause") == 1) noPressUntil = System.currentTimeMillis() + Tune.i("miss_hold_ms")
        if (pendingEntry != null) { Extras.note("rod first missed - no entry ($pendingEntry)"); pendingEntry = null }
        if (dist < 7.0) missStreak++
        lastMissDist = lastDist
        bumpInit(-(if (lastDist < danger() + 1.0) Tune.p("init_miss_close") else Tune.p("init_miss_far")))
        // a miss up close: they know the sword is away for a moment and walk in. Sword up, watch them
        if (Tune.i("miss_pause") == 1 && dist < 7.0 && (lastOppSword || lastClosing > 0.05)) {
            noRodUntil = System.currentTimeMillis() + 450 + Ping.ms
            Extras.note("rod missed up close - sword up, watch them" + if (missStreak >= 2) " (missed $missStreak in a row: waiting for a clean moment)" else "")
        }
    }   // the walk-in can still rod from range
    /** (not used to block rods any more: the clips rod at any range - a rod that's coming out while they step in is
     *  called off instead, see cancelRodNow)
     *  They're walking in with a sword and would reach us before the rod's round trip (~6 ticks + our delay) is
     *  over: stay on the sword. In the logs a third of the HP lost was taken holding the rod like that. */
    fun swordComing(dist: Float): Boolean {
        // inside their reach (as they've shown it) the rod is a free hit for them, walking in or not - rod in their
        // hand too: rodders swap to the sword fast enough to hit us mid-rod. Only a bow in hand is safe.
        // (except right after our own hit while it carries them away: the clips' hit-then-rod, they can't swing back yet)
        if (sinceOurHit <= 8 && lastClosing < -0.05) return false
        if (!lastOppSword) return false
        if (dist < danger()) return true
        val c = lastClosing
        if (c < 0.06) return false
        val roomTicks = (dist - danger()) / c
        return roomTicks < 6.0 + Ping.ticks()
    }
    /** rhythm rods: on everywhere (clips: hit, then rod) except while chasing someone our own hit just sent flying
     *  (the hit-then-rod window right after the hit is a separate rule and still allowed) */
    fun rhythmRods(oppHealth: Float) = !(phase == Phase.FIGHT && sinceOurHit in 6..14 && lastDist > 4.0) || oppHealth <= 4f
    /** after a few missed rods: mix the rhythm up (longer, uneven gaps) so it isn't a steady back-and-forth */
    fun gapMul(dist: Float = 0f) = if (Tune.i("miss_pause") == 1 && holdSince >= 0 && dist < 6f && !closeRodsLanding()) 1.0 + Math.random() * 0.8 else 1.0
    @Volatile private var lastDist = 99.0
    fun eating() = System.currentTimeMillis() < eatingUntil

    fun hud(): String = (if (style != "unknown") "[$style] " else "") + when (phase) {
        Phase.OPENER -> "opener (rods $rods" + (if (holdSince >= 0) ", mixing it up" else "") + (if (spacingNow) ", spacing" else "") + ")"
        Phase.ENTRY -> if (critJumpAt >= 0) "entry - jump crit" else "entry"
        Phase.FIGHT -> "fight ($mode)"
        Phase.RESET -> "reset"
    } + (if (critTries > 0) "  crits $critHits/$critTries" else "") + (if (Ping.known()) "  delay ~${Ping.ms}ms" else "") + "  their reach ~${"%.1f".format(java.util.Locale.ROOT, reachNow)}  rod score ${"%+.1f".format(java.util.Locale.ROOT, rodScore)}" + (if (nearTicks > 100) "  rods %.1f/s (clips 2.3)".format(java.util.Locale.ROOT, nearCasts / (nearTicks / 20.0)) else "") +
        (entryReason?.let { r -> val s = entryScores["open:$r"]; if (s != null && s.n >= 3) "  [$r: ${"%+.1f".format(java.util.Locale.ROOT, s.mean())}]" else "" } ?: "")

    private fun hasGap(p: EntityPlayer) = (0..8).any { p.inventory.getStackInSlot(it)?.unlocalizedName?.lowercase()?.contains("applegold") == true }

    private fun endCrit() { if (critJumpAt >= 0) Movement.stopJumping(); critJumpAt = -1; Mouse.critHold = false }
    fun critJumping() = critJumpAt >= 0

    fun tick(p: EntityPlayer, opp: EntityPlayer, dist: Double, closing: Double, oppHit: Boolean, selfHit: Boolean, rushing: Boolean) {
        tickNo++
        Movement.backWatch()
        // their sword hit: where were they on our screen the tick before (after it, the knockback has moved us)
        val prevDist = lastDist
        val heldNow = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        if (reachLoadedFor != opp.name) loadReach(opp.name)
        if (selfHit && heldNow.contains("sword") && prevDist in 2.5..9.0) {
            // log every hit: how far, and what they were doing (lag = they were running in; reach = they weren't)
            val dx0 = opp.posX - p.posX; val dz0 = opp.posZ - p.posZ; val dd0 = Math.hypot(dx0, dz0).coerceAtLeast(0.1)
            val theirIn = -((opp.posX - opp.lastTickPosX) * dx0 + (opp.posZ - opp.lastTickPosZ) * dz0) / dd0   // their own speed toward us
            Extras.note("hit taken from %.1f: they move in %.2f b/t, sprint=%s, delay %dms".format(java.util.Locale.ROOT,
                prevDist, theirIn, opp.isSprinting, Ping.ms))
            if (prevDist > 4.8 + Ping.extra() && theirIn < 0.05) {
                cheatPts++
                if (cheatPts >= 2 && !suspect) { suspect = true; Extras.note("they hit from far while not moving in: likely reach - careful") }
            }
            if (prevDist > Tune.p("swing_dist") + Ping.extra()) outreachTicks.add(tickNo)
            reachHits.add(prevDist)
            if (reachHits.size > 20) reachHits.removeAt(0)
            val s = reachHits.sorted()
            val med = s[s.size / 2]                               // typical hit, so one or two freak ones don't decide
            val w = minOf(1.0, reachHits.size / 4.0)
            reachNow = (med * w + reachPrior * (1 - w)).coerceIn(3.3, Tune.p("reach_cap"))
            if (s.size >= 3) noRodTopNow = (s[minOf(s.size - 1, (s.size * 0.8).toInt())] + Tune.p("norod_margin")).coerceIn(Tune.p("follow_dist") + 1.0, 6.4)
            if (Math.abs(reachNow - reachNoted) >= 0.3) {
                reachNoted = reachNow
                Extras.note("they hit us from ~${"%.1f".format(java.util.Locale.ROOT, reachNow)} on our screen")
            }
        }
        since++
        lastTickAt = System.currentTimeMillis()
        if (opp.isSwingInProgress && opp.swingProgressInt <= 1) oppSwingAgo = 0 else oppSwingAgo++
        sinceOurHit++; sinceTheirHit++
        if (lastMyHp >= 0 && p.health < lastMyHp) takenBy[phase.ordinal] += (lastMyHp - p.health).toDouble()
        if (lastOppHp >= 0 && opp.health < lastOppHp) dealtBy[phase.ordinal] += (lastOppHp - opp.health).toDouble()
        lastMyHp = p.health; lastOppHp = opp.health
        if (selfHit) sinceTheirHit = 0
        if (oppHit) { taken = 0; dealt++; sinceOurHit = 0
            swordHit = p.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true && prevDist < 4.3 }
        if (selfHit) { taken++; dealt = 0 }

        val ux = (opp.posX - p.posX) / dist.coerceAtLeast(0.1); val uz = (opp.posZ - p.posZ) / dist.coerceAtLeast(0.1)
        val oyaw = Math.toRadians(opp.rotationYaw.toDouble())
        val theirLook = -Math.sin(oyaw) * -ux + Math.cos(oyaw) * -uz     // 1 = looking straight at us
        outreachTicks.removeAll { tickNo - it > 160 }
        // room behind us, and diagonally back-left / back-right (right = D while facing them = (-uz, ux))
        val s2 = Math.sqrt(0.5)
        backRoom = room(p, -ux, -uz)
        leftRoom = room(p, (-ux + uz) * s2, (-uz - ux) * s2)
        rightRoom = room(p, (-ux - uz) * s2, (-uz + ux) * s2)
        if (circleHeld > 0) circleHeld--
        val curRoom = when (circleSideNow) { -1 -> leftRoom; 1 -> rightRoom; else -> 0.0 }
        if (circleHeld == 0 || curRoom < 1.0) {
            circleSideNow = when {
                maxOf(leftRoom, rightRoom) < 1.0 -> 0
                Math.abs(leftRoom - rightRoom) < 0.5 && circleSideNow != 0 && curRoom >= 1.0 -> circleSideNow
                leftRoom >= rightRoom -> -1
                else -> 1
            }
            circleHeld = 15
        }
        turnedTicks = if (theirLook < 0.25) turnedTicks + 1 else 0
        val turned = turnedTicks >= 3
        val oppItem = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        // off the sword = on the bow or eating/drinking. NOT the rod: rodders hold it most of the time, and walking
        // into a rodder on that "opening" lost almost every exchange in the logs
        offSwordTicks = if (!oppItem.contains("sword") && !oppItem.contains("fishing")) offSwordTicks + 1 else 0
        val noSword = !oppItem.contains("sword")
        if (oppItem.contains("fishing")) oppRodTicks++ else { if (oppRodTicks > 0) learnOpen("their rod", oppRodTicks); oppRodTicks = 0 }
        if (offSwordTicks == 0 && lastOffSwordTicks > 0 && oppItem.contains("sword")) learnOpen("off the sword", lastOffSwordTicks)
        if (turnedTicks == 0 && lastTurnedTicks > 0) learnOpen("turned", lastTurnedTicks)
        lastOffSwordTicks = offSwordTicks; lastTurnedTicks = turnedTicks
        coverNow = !p.onGround && p.motionY > 0.0 || p.hurtTime > 0
        selfOpen = RodState.busy() || Mouse.isUsingProjectile() || !p.onGround && p.motionY > 0.0 || p.hurtTime > 0
        val offSword = offSwordTicks >= 5                                // not just a quick rod flick
        if (selfHit && dist > 4.5) pokeTicks.add(tickNo)
        pokeTicks.removeAll { tickNo - it > 60 }
        val diff = p.health - opp.health
        lastDist = dist
        lastClosing = closing; lastOppSword = oppItem.contains("sword"); lastOppItem = oppItem
        // rod moments
        oppLateral = Math.abs((opp.posX - opp.lastTickPosX) * -uz + (opp.posZ - opp.lastTickPosZ) * ux)
        landedAgo = if (oppWasAir && opp.onGround) 0 else landedAgo + 1
        oppWasAir = !opp.onGround
        theirCastAgo = if (opp.fishEntity != null && !theirHookOut) 0 else theirCastAgo + 1
        whiffAgo = if (oppSwingAgo == 0 && !selfHit && dist > 3.3) 0 else whiffAgo + 1
        // a wall / map border (barriers count) right behind us: backing into it just gets us pinned
        wallBehind = solid(p.posX - ux * 0.9, p.posY + 0.5, p.posZ - uz * 0.9) || solid(p.posX - ux * 0.9, p.posY + 1.5, p.posZ - uz * 0.9) ||
            solid(p.posX - ux * 1.6, p.posY + 0.5, p.posZ - uz * 1.6) ||
            // further back and at the back diagonals (we back off diagonally): see it before we're on it
            (Tune.i("border_aware") == 1 && borderDist(p.posX - ux * 2.0, p.posZ - uz * 2.0) < Tune.p("border_margin")) ||
            (Tune.i("wall_look") == 1 && (wallAt(p, -ux, -uz, Tune.p("wall_look_dist")) ||
                wallAt(p, -ux - uz, -uz + ux, Tune.p("wall_look_dist") * 0.7) || wallAt(p, -ux + uz, -uz - ux, Tune.p("wall_look_dist") * 0.7)))
        if (holdTicks > 0) holdTicks--
        updateStyle(p, opp, dist, closing, oppItem)
        updateEdges(p, opp, ux, uz, dist)
        // their rod came back without hooking us
        val hookOut = opp.fishEntity != null
        theirRodMissed = theirHookOut && !hookOut && sinceTheirHit > 12
        theirHookOut = hookOut
        if (dist < 9.0) {
            nearTicks++
            if (p.heldItem?.unlocalizedName?.lowercase()?.contains("fishing") == true) rodTicks++
        }
        mode = when {
            taken >= 2 || diff <= -4f -> "careful"
            diff >= 4f || opp.health <= Tune.p("low_hp") || dealt >= 2 || (opp.hurtTime > 0 && dist < 4.0) -> "press"
            else -> "even"
        }

        // (before the phase change below, which ends the jump)
        if (critJumpAt >= 0 && oppHit && !p.onGround && p.fallDistance > 0f) { critHits++; Extras.note("jump crit landed") }

        when (phase) {
            Phase.OPENER -> {
                if (pendingGo) {
                    pendingGo = false
                    val why = pendingEntry; pendingEntry = null
                    if (why != null && dist < 6.5) { Extras.note("rod landed - now the sword ($why)"); go(Phase.ENTRY, why); entryReason = why; entryCrit = false; entryMyHp = p.health; entryOppHp = opp.health }
                }
                if (pendingEntry != null && tickNo - pendingAt > 30) pendingEntry = null
                if (dist > 9.0) since = 0                      // still far: the opener starts when it gets near
                // an opening is only ours if they didn't just get us too (hit / rod on us / we're still flinching):
                // in the logs every losing entry was a trade the bot read as an advantage
                val clean = sinceTheirHit > Tune.i("trade_window") && p.hurtTime == 0 && opp.fishEntity?.caughtEntity !== p
                when {
                    dist < Tune.p("fight_dist") -> go(Phase.FIGHT, "they came in")
                    rushing -> enter("rod landed", p, opp)
                    // standing off while they bow or rod us from range only loses health: take it to them (only while
                    // they're on the bow/rod - sword "pokes" from out there are our delay, walking in on those loses)
                    Tune.i("poke_entry") == 1 && pokeTicks.size >= 2 && dist > 4.5 && !oppItem.contains("sword") -> enter("they're poking us - go in", p, opp)
                    // a real opening we can get to in time: go the same tick (no extra confirmation wait)
                    Tune.i("open_on") == 1 && pendingEntry == null && p.hurtTime == 0 && !RodState.busy() && opp.fishEntity?.caughtEntity !== p &&
                        openingNow(opp, dist, oppItem)?.let { o ->
                            if (openingOk("opening: ${o.first}")) {
                                Extras.note("opening: %s, %.0f ticks vs %.0f to get there - go".format(java.util.Locale.ROOT, o.first, o.second, o.third))
                                enter("opening: ${o.first}", p, opp); true
                            } else false
                        } == true -> {}
                    !clean -> {}
                    // ---- a little aggression, only where backing off is about to fail:
                    // cornered (wall / edge behind, no room to slide): rod them as they come; if the rod can't go or
                    // didn't stop them, step in on our terms instead of getting pinned
                    Tune.i("aggr_corner") == 1 && cornered() && oppItem.contains("sword") && dist < danger() + 1.5 && closing > 0.03 ->
                        if (System.currentTimeMillis() - rodRequestAt > 700 && !requestRod("cornered - rod them") && dist < danger())
                            enter("cornered - step in", p, opp)
                    // out-reached (hit twice lately from beyond our swing range) and hanging at their reach: get out to
                    // rod range if there's room, else step in right after their swing
                    Tune.i("aggr_outreach") == 1 && outreached() && oppItem.contains("sword") && dist < danger() &&
                        dist > Tune.p("swing_dist") + Ping.extra() ->
                        if (backRoom >= 2.5) {
                            spaceTicks = 0
                            if (tickNo - outreachNoteAt > 40) { outreachNoteAt = tickNo; Extras.note("out-reached - back out to rod range") }
                        } else if (oppSwingAgo in 1..3) {
                            if (Tune.i("outreach_step") == 1) enter("out-reached - step in after their swing", p, opp)
                            else requestRod("out-reached, no room - rod them after their swing")
                        }
                    // inside their reach and they're still coming: backing up is slower than their walk, standing is
                    // the worst (they hit, we can't). Step all the way in - our own movement shows on our screen at
                    // once, theirs late. Scored like any opening, so it stops if it doesn't pay against them.
                    // they walk in on us without us having landed a rod: rod them as they come (the clip), and the
                    // sword follows if it lands
                    oppItem.contains("sword") && dist < danger() && closing > 0.1 ->
                        if (Tune.i("walkin_rod") == 1) { requestRod("they walk in - rod them") } else enter("inside their reach - step in", p, opp)
                    // backed off as long as it should (or a wall is behind) and they keep following: don't keep running
                    dist < danger() && dist > 3.6 && !oppItem.contains("bow") && (spaceTicks >= Tune.i("space_ticks") || wallBehind) && sinceTheirHit > 6 ->
                        if (!wallBehind && Tune.i("walkin_rod") == 1) { requestRod("they keep following - rod them") }
                        else enter(if (wallBehind) "wall behind - step in" else "they keep following - step in", p, opp)
                    dist < 6.5 && turned -> enter("they turned", p, opp)
                    dist < 6.5 && offSword && opp.fishEntity == null -> enter("they're off the sword", p, opp)
                    Tune.i("aggr_whiff") == 1 && dist in 3.3..4.8 && oppSwingAgo in 1..3 && !selfHit -> enter("they whiffed", p, opp)
                    // they're low - but only an opening if we aren't lower (going in at 1 hp vs 3 lost it)
                    dist < 7.0 && opp.health <= Tune.p("low_hp") && p.health >= opp.health && rodAhead() -> enter("they're low", p, opp)
                    dist < Tune.p("bow_entry_dist") && oppItem.contains("bow") -> enter("they're on the bow", p, opp)
                    // their rod came back empty: they're switching back, nothing coming for a moment
                    // (their rod missing isn't our advantage - in the logs half the entries were this. Off unless the
                    // trainer finds it pays, and only while we're ahead in the rod exchange)
                    Tune.i("entry_their_miss") == 1 && rodAhead() && theirRodMissed && dist in 3.5..7.5 -> enter("their rod missed", p, opp)
                    // on the edge: knock them off
                    oppEdge != null && dist < 6.0 && Tune.i("edge_push") == 1 -> enter("they're by an edge", p, opp)
                }
                // missed rods: after opener_rods with no hit, stop rodding and wait; re-arm after opener_ms
                if (phase == Phase.OPENER) {
                    // (off by default now: the clips keep one steady rhythm whether rods land or not)
                    if (Tune.i("rhythm_pause") == 1 && holdSince < 0 && rods >= Tune.i("opener_rods") && !RodState.busy()) {
                        holdSince = tickNo; Extras.note("rods missed - mix up the rhythm")
                    } else if (holdSince >= 0 && (tickNo - holdSince) * 50 > Tune.i("opener_ms")) {
                        holdSince = -1; rods = 0
                    }
                }
            }
            Phase.ENTRY -> when {
                oppHit && dist < 3.8 -> go(Phase.FIGHT, "first hit in")
                // they hit us first while we're still out of reach: the opening wasn't real. Back to the opener
                // instead of running into the next one
                selfHit && dist > 3.6 + Ping.extra() && sinceOurHit > since -> go(Phase.OPENER, "they hit back first")
                selfHit || dist < 2.2 -> go(Phase.FIGHT, "contact")
                since > 30 && dist > 5.5 -> go(Phase.OPENER, "they got away")
                since > 40 -> go(Phase.FIGHT, "contact")
            }
            Phase.FIGHT -> {
                val need = if (mode == "press") Tune.i("reset_hits") + 1 else Tune.i("reset_hits")
                // the exchange is over the moment we come apart - unless it's our own hit sending them off (that's
                // our combo: keep chasing). Then straight into the next opener, no waiting.
                val ourCombo = sinceOurHit < 12
                // their hit just knocked us back: the rod is the answer as they chase in, so the opener starts closer
                val knockedBack = sinceTheirHit < 8 && closing < -0.1 && dist > Tune.p("opener_dist_hit")
                farTicks = if (dist > Tune.p("opener_dist") || (dist > 3.8 && closing < -0.12) || knockedBack) farTicks + 1 else 0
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

        // ---- stance: hold ground by default (strafe + rod them as they walk in, like the clips), give ground only with
        // a reason, press when ahead
        val hpDiff = p.health - opp.health
        val behind = rodScore < -Tune.p("ground_rod_behind") || -hpDiff >= Tune.p("ground_hp_behind") || outreached() ||
            (taken >= 2 && sinceTheirHit < 40)
        val ahead = Tune.i("press") == 1 && !behind && (rodScore >= Tune.p("press_rod_ahead") || hpDiff >= Tune.p("press_hp_ahead") || closing < -0.08)
        // momentum this tick: hits both ways, their misses; then fade toward 0
        if (oppHit) bumpInit(1.0)
        if (selfHit) bumpInit(-1.0)
        if (theirRodMissed) bumpInit(0.5)
        if (whiffAgo == 0) bumpInit(0.4)
        initiative *= (1.0 - 50.0 / Tune.p("init_fade_ms")).coerceIn(0.5, 1.0)
        // the rod exchange is about the last couple of seconds, not the whole game: a rod from 2 s ago barely counts
        rodScore *= (1.0 - 50.0 / Tune.p("rod_score_fade_ms")).coerceIn(0.5, 1.0)
        // a close miss (or anything that swung it hard their way) with them on the sword, facing us, in reach + 1:
        // a step or two of ground for that moment
        val theirMoment = initiative <= -Tune.p("init_give") && dist < danger() + 1.0 && oppItem.contains("sword") && theirLook > 0.5
        if (theirMoment && momentTicks == 0 && stance != "moment") momentTicks = 8
        if (momentTicks > 0) momentTicks--
        val newStance = when {
            momentTicks > 0 && !behind -> "moment"
            behind -> "give"
            System.currentTimeMillis() < noPressUntil -> "hold"
            ahead && initiative >= 0.0 -> "press"
            !ahead && initiative >= Tune.p("init_step") -> "press"          // they just missed: take a step
            else -> "hold"
        }
        if (newStance != stance) {
            val was = stance
            stance = newStance
            Extras.note(when (newStance) {
                "moment" -> "missed close - give ground for a moment"
                "give" -> "giving ground - " + when { rodScore < -Tune.p("ground_rod_behind") -> "behind on rods"; -hpDiff >= Tune.p("ground_hp_behind") -> "behind on hp"; outreached() -> "out-reached"; else -> "ate a combo" }
                "press" -> (if (was == "moment" || was == "hold" && ahead) "got the ground back - pressing" else "pressing") + " - " + when {
                    !ahead -> "they missed, take a step"; rodScore >= Tune.p("press_rod_ahead") -> "ahead on rods"; hpDiff >= Tune.p("press_hp_ahead") -> "ahead on hp"; else -> "they back off" }
                else -> if (ahead && initiative < 0.0) "missed - hold (initiative %.1f)".format(java.util.Locale.ROOT, initiative) else "holding ground"
            })
        }
        // pressed them against a wall / edge: that's an opening
        if (stance == "press" && Tune.i("press_pin") == 1 && phase == Phase.OPENER && dist <= 5.5) {
            val wallThem = solid(opp.posX + ux * 1.0, opp.posY + 0.5, opp.posZ + uz * 1.0) || solid(opp.posX + ux * 1.0, opp.posY + 1.5, opp.posZ + uz * 1.0) ||
                (opp.onGround && drop(opp.posX + ux * 1.2, opp.posY, opp.posZ + uz * 1.2))
            if (wallThem) enter("pressed them into a wall", p, opp)
        }

        // ---- opener spacing: they're walking in without giving anything -> give ground, keep them at rod range
        // Only a real drop right behind stops it (any small step down used to block it all game).
        val wasSpacing = spacingNow
        spacingNow = false
        // Back out while they walk in toward their reach, or whenever we're inside it and they aren't charging (a
        // charge inside it is the step-in above). Only a real drop right behind stops it.
        val dropRightBehind = p.onGround && drop(p.posX - ux * 1.2, p.posY, p.posZ - uz * 1.2)
        val inReach = lastOppSword && dist < danger()
        if (phase == Phase.OPENER && dist in 3.6..(holdDist() - 0.3) && ((closing > 0.05 && stance == "give") || inReach) && !(inReach && closing > 0.1) &&
            !selfHit && spaceTicks < Tune.i("space_ticks") && !dropRightBehind && !wallBehind && !eating()) {
            spacingNow = true; spaceTicks++
            if (!wasSpacing) Extras.note("spacing: ${if (inReach) "inside their reach" else "they walk in"} at ${"%.1f".format(java.util.Locale.ROOT, dist)}")
        }

        if (stance == "moment" && (phase == Phase.OPENER || phase == Phase.RESET) && !wallBehind && !dropRightBehind && !eating()) spacingNow = true

        if (following()) {
            if (selfHit) { followUntil = 0L; Extras.note("they hit us on the way in - stop the follow") }
            else if (Tune.i("follow_vs_rod") != 1 && (oppItem.contains("fishing") || opp.fishEntity != null)) { followUntil = 0L; Extras.note("they went to the rod - stop the follow") }
            else if (dist <= Tune.p("follow_dist") + 0.3) {
                // the logs: rods landed 8-30 times a game but only 2-18 hp dealt - the walk-in ended in a close rod
                // (now blocked under the rod floor) or nothing. Arrived while our rod is still fresh: sword in.
                if (!requestRod("followed in to %.1f - close rod".format(java.util.Locale.ROOT, dist)) && Tune.i("follow_sword") == 1 &&
                    tickNo - ourRodLandedTick <= Tune.i("follow_sword_ticks") && p.hurtTime == 0)
                    enter("rod landed", p, opp)
                followUntil = 0L
            }
            else spacingNow = false
        }

        // ---- hit and out / losing the trade (the clips: hit, back out, rod them as they come). Pressing on after
        // the hit, or trading on while behind, is where most HP went in the logs
        if (backOutTicks > 0) backOutTicks--
        if (counterTicks > 0) counterTicks--
        // the exchange is over once we're well apart: the next one counts its own hits
        if (dist > Tune.p("close_norod_dist") + 1.5) dealt = 0
        // chased while backing out: a sprinter is faster than our backpedal, so turn and hit them as they run in
        if (backOutTicks > 0 && Tune.i("chase_counter") == 1 && dist < Tune.p("chase_dist") && closing > 0.12 && p.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true) {
            backOutTicks = 0; counterTicks = 10
            Extras.note("they chase the back-out (%.1f) - turn and hit".format(java.util.Locale.ROOT, dist))
        }
        if (Tune.i("hit_out") == 1 && backOutTicks == 0 && counterTicks == 0 && dist < Tune.p("close_norod_dist") + 0.3) {
            val afterOurHit = swordHit && sinceOurHit in 2..20 && sinceOurHit < sinceTheirHit
            val recovered = closing > -0.03 && theirLook > 0.5
            val why = when {
                taken >= 2 && sinceTheirHit < 15 -> "losing the trade - back out"
                Tune.i("trade_out") == 1 && taken >= 1 && sinceTheirHit < 6 && sinceOurHit in (sinceTheirHit + 1)..20 -> "traded a hit - back out"
                afterOurHit && dealt >= Tune.i("hit_out_hits") -> "got $dealt in - back out"
                afterOurHit && recovered -> "hit in, they're turning back - out"
                phase == Phase.RESET -> "reset - back out"
                else -> null
            }
            if (why != null) { backOutTicks = Tune.i("hit_out_ticks"); Extras.note(why) }
        }
        if (backOutTicks > 0) {
            // the clips: after the hits he leaves all the way to rod range (8+), not a step back into their reach
            if (dist >= (if (Tune.i("out_far") == 1) noRodTop() + 0.5 else maxOf(Tune.p("close_norod_dist") + 0.8, Tune.p("rod_floor")))) {
                backOutTicks = 0
                if (Tune.i("out_rod") == 1) requestRod("backed out to %.1f - rod straight away".format(java.util.Locale.ROOT, dist))
            }
            else if (!wallBehind && !dropRightBehind) spacingNow = true
        }

        // ---- commit: never a sword held up at 4-6.5 blocks with nothing happening (it looked lost: no rod, no hit).
        // Within ~0.25 s: they really come -> sword fight (nothing to do here); they're open -> jump in; otherwise rod
        // (from inside their reach + 0.5: a step or two back first)
        val heldSwordNow = p.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true
        notClosingTicks = if (closing <= 0.03) notClosingTicks + 1 else 0
        if (notClosingTicks >= 3 && System.currentTimeMillis() < noRodUntil) { noRodUntil = 0L; Extras.note("sword up, they didn't come - rods back on") }
        if (swordFollowUntil > 0L && dist > Tune.p("swing_dist") + 0.5 && closing <= 0.0) swordFollowUntil = 0L
        val idleNow = heldSwordNow && dist in 4.0..6.5 && !RodState.busy() && !Mouse.isUsingProjectile() && !eating() &&
            sinceOurHit > 3 && sinceTheirHit > 3 && closing < 0.12 && phase != Phase.ENTRY
        swordIdle = if (idleNow) swordIdle + 1 else 0
        if (commitBack > 0) {
            commitBack--
            if (!wallBehind && !dropRightBehind) spacingNow = true
            if (commitBack == 0 || dist >= noRodTop() + 0.2) { commitBack = 0; requestRod("backed out to %.1f - rod".format(java.util.Locale.ROOT, dist)) }
        } else if (swordIdle >= 5) {
            swordIdle = 0
            // only an opening we can still reach in time (a stale one was a slow walk into their first hit)
            val open = openingNow(opp, dist, oppItem) != null
            when {
                open && dist <= 4.8 && (phase == Phase.OPENER || phase == Phase.RESET) -> enter("sword up and they're open - jump in", p, opp)
                Tune.i("no_mid_rod") == 1 && !following() && dist < noRodTop() + 0.2 && !wallBehind && !dropRightBehind -> {
                    commitBack = 6; Extras.note("sword up at %.1f inside their reach - step back, then rod".format(java.util.Locale.ROOT, dist)) }
                else -> requestRod("sword up 0.25s, they didn't come - rod")
            }
        }

        // ---- the band (inside where they hit us from, outside our sword): never stand or rod here. They come in ->
        // meet them (they run into our swing); they don't -> slide out diagonally past it, then the rods go again
        val opener = phase == Phase.OPENER || phase == Phase.RESET
        // ---- they charge us from rod range: walking forward into it cost 12 hp for 3 dealt in the 05:15-05:21
        // games (their delayed reach meets us first). Stop the forward walk (strafe on, rod from out here); once they
        // cross rod_floor the zone below commits us in on our timing.
        if (rushHold > 0) rushHold--
        if (Tune.i("rush_hold") == 1 && lastOppSword && turnedTicks == 0 && closing > Tune.p("rush_hold_closing") &&
            dist >= Tune.p("rod_floor") && dist < Tune.p("rush_hold_max") && tickNo - ourRodLandedTick > 6) {
            if (rushHold == 0) Extras.note("they charge from %.1f - stop walking in, let them come".format(java.util.Locale.ROOT, dist))
            rushHold = 4
            if (following()) followUntil = 0L
        }
        // ---- the zone (fight_dist .. rod_floor) at someone sword-up and facing us: never stand, strafe in place, rod
        // or slowly back up here. They come / our rod just landed -> commit in (under 3 we win the trades); they
        // don't -> leave diagonally past rod_floor, then rod from there.
        if (Tune.i("zone_all") == 1 && opener && lastOppSword && meetTicks == 0 && turnedTicks == 0 && !following() &&
            dist > Tune.p("fight_dist") && dist < Tune.p("rod_floor") && !eating()) {
            val fresh = tickNo - ourRodLandedTick <= Tune.i("follow_sword_ticks")
            // the 05:35-05:43 games: walking in on a sword that's coming at us (no rod landed) cost 42 hp for 10 at
            // 3-4.5 - their delayed swing lands first. Commit only off our landed rod (they're knocked back); them
            // walking at us without that -> sidestep (no forward, strafe on) and let them walk into our swing.
            if (fresh && p.hurtTime == 0) {
                if (tickNo - zoneNoteAt > 10) { zoneNoteAt = tickNo; enter("rod landed", p, opp) }
            } else if (closing > 0.05 && p.hurtTime == 0 && Tune.i("commit_fresh_only") == 0) {
                if (tickNo - zoneNoteAt > 10) { zoneNoteAt = tickNo; enter("in their range - commit", p, opp) }
            } else if (closing > 0.05) {
                if (rushHold == 0) Extras.note("they come at %.1f, no rod landed - sidestep, let them walk in".format(java.util.Locale.ROOT, dist))
                rushHold = 4; spacingNow = false; backOutTicks = 0
            } else if (!wallBehind && !dropRightBehind) spacingNow = true
        }
        if (Tune.i("band_all") == 1 && opener && lastOppSword && meetTicks == 0 && bandBlocked(dist) && dist > Tune.p("fight_dist")) {
            val meetOk = closing > 0.08 && openingOk("in their range, they come - meet them") && (dist <= Tune.p("meet_max") || closing >= 0.25)
            if (meetOk) meet("in their range, they come - meet them", p, opp)
            else if (!wallBehind && !dropRightBehind) spacingNow = true
        }
        // backing out but they keep up (the gap isn't growing): backpedalling loses to their walk - meet them instead
        if (spacingNow) { if (spaceRun == 0) spaceRunDist = dist; spaceRun++ } else spaceRun = 0
        // the logs: backpedalling in 4.5-6.5 while they walk at us cost 27 hp in 5 losses and dealt 0 - they walk as
        // fast as we back up and swing first. So after a couple of ticks of them coming: stop backing. Close enough ->
        // meet them; further out -> stand and strafe, sword ready, they walk into our swing.
        val quick = Tune.i("no_backpedal") == 1
        val needRun = if (quick) Tune.i("backpedal_ticks") else 5
        if (Tune.i("follow_meet") == 1 && spaceRun >= needRun && (quick || dist <= spaceRunDist + 0.1) &&
            closing > (if (quick) Tune.p("backpedal_closing") else 0.03) && lastOppSword &&
            heldSwordNow && dist > 2.5 && dist < noRodTop() + 0.3) {
            spaceRun = 0; backOutTicks = 0; commitBack = 0; counterTicks = 10
            val why = "they come at the back-out (%.1f) - stop backing, meet them".format(java.util.Locale.ROOT, dist)
            if (Tune.i("commit_fresh_only") == 0 || rodFresh() || dist < Tune.p("fight_dist")) meet(why, p, opp)
            if (meetTicks == 0) {
                if (Tune.i("zone_all") == 1 && dist < Tune.p("rod_floor") && p.hurtTime == 0) {
                    if (rodFresh()) enter("rod landed", p, opp)
                    else if (Tune.i("commit_fresh_only") == 1) { rushHold = 4; spacingNow = false }
                    else enter("in their range - commit", p, opp)
                }
                if (meetTicks == 0 && phase != Phase.ENTRY) { meetTicks = 8; Extras.note("they come at the back-out (%.1f) - stop backing, stand and strafe".format(java.util.Locale.ROOT, dist)) }
            }
        }
        if (comboCommitAsk) {
            comboCommitAsk = false
            if (dist < Tune.p("rod_floor") && lastOppSword) {
                comboCommitTicks = 12; backOutTicks = 0; commitBack = 0; rushHold = 0
                if (opener) enter("comboed, can't rod - turn and fight", p, opp)
                else Extras.note("comboed, can't rod - turn and fight")
            }
        }
        if (comboCommitTicks > 0) { comboCommitTicks--; spacingNow = false; backOutTicks = 0 }
        if (meetTicks > 0) { meetTicks--; spacingNow = false }
        // backing out: tap A / D at an angle (they have to re-aim across our delayed position), open side only if one
        // is blocked
        if (spacingNow && Tune.i("back_tap") == 1) {
            if (--tapTicks <= 0) { tapSide = -tapSide; tapTicks = 3 + (Math.random() * 4).toInt() }
            tapNow = when { leftRoom < 1.0 && rightRoom < 1.0 -> 0; leftRoom < 1.0 -> 1; rightRoom < 1.0 -> -1; else -> tapSide }
        } else tapNow = circleSideNow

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
            // only when they can't swing back: turned away, off the sword, or flinching from a clean hit (not with a
            // big delay - what we see of their flinch is already old). Never into someone facing us sword out.
            val rodStop = Tune.i("crit_after_rod") == 1 && tickNo - ourRodLandedTick <= 12
            val safe = (turned || noSword || rodStop || (opp.hurtTime > 0 && Ping.ms < 170)) && critOk() && !edgeBehindUs
            val ticksToReach = (dist - 3.2) / closing.coerceAtLeast(0.12)
            val lead = Tune.p("crit_lead")
            if (safe && dist > 3.2 && dist <= Tune.p("crit_max") && ticksToReach in (lead - 1.5)..(lead + 1.0)) {
                Movement.startForward(); Movement.startSprinting()
                Movement.startJumping()
                critJumpAt = tickNo; critTries++; Mouse.critHold = true; entryCrit = true
                Extras.note("jump crit in")
            }
        }
        // ---- fight jump crit: after our sword hit they can't take damage for ~10 ticks (server). Jump so we're coming
        // down when that runs out: our hit is seen half our delay late and our jump lands half our delay late, so the
        // wait is crit_fight_lead minus our whole delay in ticks. Off for the match if they keep punishing the jumps.
        if (Tune.i("fight_crit") == 1 && critJumpAt < 0 && phase == Phase.FIGHT && p.onGround && swordHit &&
            sinceOurHit < sinceTheirHit && !Mouse.isUsingProjectile() && !RodState.busy() && !edgeBehindUs && !eating() &&
            dist in 2.0..3.8 && !(fcTries >= 4 && fcPunished * 2 > fcTries) && critOk()) {
            val wait = Math.round(maxOf(0.0, Tune.p("crit_fight_lead") - Ping.ticks())).toInt()
            if (sinceOurHit == wait) {
                Movement.startJumping()
                critJumpAt = tickNo; critTries++; fcTries++; fightCrit = true; Mouse.critHold = true
                Extras.note("jump crit in the fight (hit %d ticks ago)".format(sinceOurHit))
            }
        }
        if (critJumpAt >= 0) {
            val t = tickNo - critJumpAt
            if (selfHit && fightCrit) { fcPunished++; if (fcTries >= 4 && fcPunished * 2 > fcTries) Extras.note("fight crits keep getting punished - off this game") }
            if (critJumpAt >= 0 && (selfHit || t > 16 || (t > 3 && p.onGround))) fightCrit = false
            if (!p.onGround) Movement.stopJumping()
            if (!p.onGround && p.motionY < 0.0) Mouse.critHold = false          // coming down: swing now
            // didn't get off the ground within 2 ticks: forget it, don't hold the swing for nothing
            if (selfHit || t > 16 || (t >= 2 && p.onGround && p.fallDistance == 0f && t < 6) || (t > 3 && p.onGround)) endCrit()
        }
    }
}
