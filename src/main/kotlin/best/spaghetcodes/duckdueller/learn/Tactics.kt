package best.spaghetcodes.duckdueller.learn

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.WorldUtils
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.init.Blocks
import java.util.Random
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * The bot's own fight decisions, learned from what worked (classic first).
 *
 * Every 3 ticks it picks one option per head:
 *   move   the bot's own fighting / push / push+strafe left / push+strafe right / hold+strafe left /
 *          hold+strafe right / back off                                                                    (within 8)
 *          (with "its own fighting" the bot's hand-written fighting keeps the keys and the next three heads rest)
 *   hit    on the next hit it lands: keep pressing / W-tap / S-tap / block-hit / long W-tap (hit-select style)
 *   jump   stay grounded / jump in / jump-reset (jump the tick it gets hit: less knockback taken)
 *   click  attack / hold fire (hit selecting: let them swing first)
 *   item   sword only / rod / bow                                                                        (3 to 14)
 * The trainer learns, for the situation right now, how each option tends to turn out (hits landed minus taken over
 * the next 1.5 s, plus how good the position it leads to is) from the bot's own fights. Several networks learn it
 * side by side: where they disagree the bot is unsure, and in "explore" matches it follows one of them at random -
 * trying things exactly where it's unsure. Without any model it plays its usual style and tries options now and then.
 * Every decision is written into the match recording.
 */
object Tactics {
    val HEADS = intArrayOf(10, 5, 3, 2, 3)
    private const val DECIDE_EVERY = 3
    private val rng = Random()

    private val action = IntArray(5)
    val recorded = IntArray(5) { -1 }
    var recordedExplore = 0; private set

    private var lastDecision = -100
    private var lastNotedMove = 0
    private val MOVE_NAMES = arrayOf("own play", "push", "push+left", "push+right", "strafe left", "strafe right", "back off", "back off+left", "back off+right", "stand still")
    private var itemDecisionTick = -100
    private var itemControlled = false
    private var resetFwdOff = 0
    private var resetDelay = 0
    private var jumpResetIn = -1
    private var resetBack = 0
    private var jumpTicks = 0
    private var engaged = false
    private var stickyMove = -1      // an option being tried out is kept for a few decisions (a real try, not a flicker)
    private var stickyLeft = 0

    private var nets: List<(DoubleArray) -> DoubleArray> = emptyList()
    private var exploreMode = false

    private var prior: ((DoubleArray) -> DoubleArray)? = null

    /** What players who beat the bot did here (option scores): tries are drawn from it instead of at random. */
    fun usePrior(p: ((DoubleArray) -> DoubleArray)?) { prior = p }

    private fun tryOption(pq: DoubleArray?, off: Int, n: Int, allowed: (Int) -> Boolean): Int {
        if (pq == null) return rng.nextInt(n)
        var m = Double.NEGATIVE_INFINITY
        for (i in 0 until n) if (allowed(i)) m = maxOf(m, pq[off + i])
        val w = DoubleArray(n) { if (allowed(it)) Math.exp(pq[off + it] - m) else 0.0 }
        // mostly what winners do, sometimes anything (so nothing is never tried)
        if (rng.nextDouble() < 0.25) return rng.nextInt(n)
        var r = rng.nextDouble() * w.sum()
        for (i in 0 until n) { r -= w[i]; if (r <= 0) return i }
        return n - 1
    }

    /** The learned networks (empty = none), and whether this is an explore match. */
    fun use(q: List<(DoubleArray) -> DoubleArray>, explore: Boolean, heads: IntArray? = null, margin: Double = 0.0) {
        nets = q
        exploreMode = explore
        useHeads = heads
        this.margin = margin
    }
    /** which heads the model decides (a model tested in parts: the rest stays the bot's own play) */
    private var useHeads: IntArray? = null
    /** the networks must expect at least this much better than the bot's own choice to override it */
    private var margin = 0.0
    private fun headOn(hd: Int) = useHeads?.let { hd < it.size && it[hd] == 1 } ?: true

    fun active(): Boolean = (nets.isNotEmpty() || exploreMode) && DuckDueller.config?.learnedTactics != false &&
        DuckDueller.bot?.javaClass?.simpleName == "Classic" // classic first (its kit: sword, rod, bow)

    // ------------------------------------------------------------------ situation (keep identical to trainer.py)
    const val N_MEM = 9
    const val N_TAC = Learn.N_FEATURES + 24 + N_MEM

    private fun wrap(a: Double): Double { var v = a % 360.0; if (v >= 180.0) v -= 360.0; if (v < -180.0) v += 360.0; return v }

    fun features(sl: List<Learn.Snap>, tl: List<Learn.Snap>, mode: Int, edges: Int, mem: DoubleArray): DoubleArray {
        fun s(k: Int) = sl[minOf(k, sl.size - 1)]
        fun t(k: Int) = tl[minOf(k, tl.size - 1)]
        val base = Learn.features(sl, tl, mode)
        val f = DoubleArray(N_TAC)
        System.arraycopy(base, 0, f, 0, base.size)
        val e = Learn.N_FEATURES
        val dx = t(0).x - s(0).x; val dz = t(0).z - s(0).z
        val h = sqrt(dx * dx + dz * dz).coerceAtLeast(1e-6)
        val yawToUs = Math.toDegrees(atan2(-dz, -dx)) - 90.0
        val pitchToUs = -Math.toDegrees(atan2(s(0).y + 1.2 - (t(0).y + 1.62), h))
        f[e] = wrap(yawToUs - t(0).yaw) / 30.0
        f[e + 1] = (pitchToUs - t(0).pitch) / 30.0
        val tvx = t(0).x - t(1).x; val tvz = t(0).z - t(1).z
        f[e + 2] = sqrt(tvx * tvx + tvz * tvz) * 5.0
        f[e + 3] = (t(0).y - t(1).y) * 5.0
        f[e + 4] = (s(0).y - s(1).y) * 5.0
        fun th(k: Int) = t(k).hurt > t(k + 1).hurt
        fun sh(k: Int) = s(k).hurt > s(k + 1).hurt
        var sinceT = 20; for (k in 0..20) if (th(k)) { sinceT = k; break }
        var sinceS = 20; for (k in 0..20) if (sh(k)) { sinceS = k; break }
        f[e + 5] = sinceT / 20.0
        f[e + 6] = sinceS / 20.0
        var l10 = 0; var t10 = 0; for (k in 0 until 10) { if (th(k)) l10++; if (sh(k)) t10++ }
        f[e + 7] = l10 / 3.0
        f[e + 8] = t10 / 3.0
        var sinceS40 = 40; for (k in 0 until 40) if (sh(k)) { sinceS40 = k; break }
        var sinceT40 = 40; for (k in 0 until 40) if (th(k)) { sinceT40 = k; break }
        var ours = 0; var theirs = 0
        for (k in 0 until 40) { if (th(k) && k < sinceS40) ours++; if (sh(k) && k < sinceT40) theirs++ }
        f[e + 9] = ours / 5.0
        f[e + 10] = theirs / 5.0
        f[e + 11] = if (s(0).sprint) 1.0 else 0.0
        f[e + 12] = if (t(0).sprint) 1.0 else 0.0
        var sw = 0; for (k in 0 until 20) if (t(k).swing) sw++
        f[e + 13] = sw / 10.0
        var sinceSw = 20; for (k in 0..20) if (t(k).swing) { sinceSw = k; break }
        f[e + 14] = sinceSw / 20.0
        f[e + 15] = if (t(0).use > 0) 1.0 else 0.0
        f[e + 16] = if (s(0).use > 0) 1.0 else 0.0
        f[e + 17] = if (t(0).hook == 1) 1.0 else 0.0
        f[e + 18] = if (s(0).hook == 3) 1.0 else 0.0
        for (b in 0 until 4) f[e + 19 + b] = ((edges shr b) and 1).toDouble()
        f[e + 23] = if (!t(0).ground && t(0).y - t(1).y < 0) 1.0 else 0.0
        for (i in 0 until N_MEM) f[e + 24 + i] = mem[i]
        return f
    }

    /** Drops next to us: 1 front, 2 back, 4 left, 8 right (within 1.5 blocks). */
    fun edges(p: EntityPlayer): Int =
        (if (WorldUtils.airInFront(p, 1.5f)) 1 else 0) or (if (WorldUtils.airInBack(p, 1.5f)) 2 else 0) or
            (if (WorldUtils.airOnLeft(p, 1.5f)) 4 else 0) or (if (WorldUtils.airOnRight(p, 1.5f)) 8 else 0)

    // ------------------------------------------------------------------ deciding
    private fun qOf(f: DoubleArray): DoubleArray? {
        if (nets.isEmpty()) return null
        // a model from before the options changed doesn't fit: play as if there were none until the next one
        if (nets[0](f).size != HEADS.sum()) return null
        // explore match: follow one network at random (they differ where it's unsure); otherwise their average
        if (exploreMode) return nets[rng.nextInt(nets.size)](f)
        val sum = DoubleArray(HEADS.sum())
        for (n in nets) { val q = n(f); for (i in sum.indices) sum[i] += q[i] }
        for (i in sum.indices) sum[i] = sum[i] / nets.size.toDouble()
        return sum
    }

    private fun bestOf(q: DoubleArray, from: Int, n: Int, allowed: (Int) -> Boolean): Int {
        var b = -1
        for (i in 0 until n) if (allowed(i) && (b < 0 || q[from + i] > q[from + b])) b = i
        return maxOf(b, 0)
    }

    /** melee: within 8 (all heads); else only the item head. botRod: the bot's own rod rule (the usual style). */
    private fun decide(f: DoubleArray, melee: Boolean, botRod: Boolean, dist: Double, hookOut: Boolean) {
        val q = qOf(f)
        val pq = prior?.invoke(f)?.takeIf { it.size == HEADS.sum() }
        val epsilon = when { nets.isEmpty() -> 0.3; exploreMode -> 0.1; else -> 0.03 }
        var off = 0
        var explored = 0
        for (i in 0 until 5) recorded[i] = -1
        val itemOk = { a: Int -> when (a) { 1 -> dist in 3.0..14.0 && !hookOut; 2 -> dist > 9.0; else -> true } }
        val usualItem = if (botRod && itemOk(1)) 1 else 0
        for (hd in 0 until 5) {
            val n = HEADS[hd]
            if (hd < 4 && !melee) { off += n; continue }
            val allowed: (Int) -> Boolean = if (hd == 4) itemOk else { _ -> true }
            // the moment's skills only matter when the tactics hold the keys (not while the bot fights its own way)
            if ((hd == 1 || hd == 2 || hd == 3) && action[0] == 0) { off += n; continue }
            val usual = when {
                hd == 4 -> usualItem
                hd == 1 -> 1 // W-tap
                else -> 0    // move: the bot's own fighting (the usual style)
            }
            val greedy = if (q != null && headOn(hd)) {
                val b = bestOf(q, off, n, allowed)
                // only where it expects clearly better than the usual choice (small gains are mostly noise)
                if (b != usual && allowed(usual) && q[off + b] - q[off + usual] < margin) usual else b
            } else usual
            var a = greedy
            if (hd == 0 && stickyLeft > 0) { a = stickyMove; stickyLeft--; explored = 1 }
            else if (rng.nextDouble() < epsilon) {
                val r = tryOption(pq, off, n, allowed)
                if (allowed(r)) {
                    a = r
                    if (a != greedy) {
                        explored = 1
                        if (hd == 0) { stickyMove = a; stickyLeft = 2 + rng.nextInt(3) } // hold it 9-15 ticks
                    }
                }
            }
            action[hd] = a
            recorded[hd] = a
            off += n
        }
        // no model and nothing tried on the item: the bot's own rod/bow rules stay in charge (not a choice)
        itemControlled = (q != null && headOn(4)) || recorded[4] != usualItem
        if (!itemControlled) recorded[4] = -1
        recordedExplore = explored
    }

    /**
     * Every tick in a match. Returns true while it drives the movement keys (within 8 blocks); otherwise the bot's
     * own fighting has the keys (approach, bow, rod pulls, potions...).
     */
    fun tick(p: EntityPlayer, self: List<Learn.Snap>, opp: List<Learn.Snap>, mode: Int, edges: Int, mem: DoubleArray, botRod: Boolean): Boolean {
        for (i in 0 until 5) recorded[i] = -1
        recordedExplore = 0
        if (self.size < 2 || opp.size < 2) return release()
        val f = features(self, opp, mode, edges, mem)
        val dist = f[2] * 6.0
        val busy = Mouse.isUsingProjectile() || Mouse.isUsingPotion() || Mouse.isRunningAway()
        if (dist > 14.0 || busy) { itemControlled = false; return release() }
        // the fight plan steers outside the sword fight (opener / entry / reset): its holding, spacing and timing
        // were being overridden here within 8 blocks
        // The neutral game (4.5-10) is where the games were lost (02:37-02:47: 77 hp taken for 8 dealt in the losses),
        // so the tactics decide there too ("tac_neutral"). Option 0 of the movement head is still the bot's own play,
        // so where the networks don't think another move is better the plan keeps steering.
        if (Plan.steering() && Tune.i("tac_neutral") != 1) { itemControlled = false; return release() }
        val melee = dist <= Tune.p("tac_move_max")
        val now = p.ticksExisted
        if (now - lastDecision >= DECIDE_EVERY) {
            lastDecision = now
            decide(f, melee, botRod, dist, self[0].hook > 0)
            itemDecisionTick = now
            // in the debug log, so the games can be read: what the tactics took over with
            val mv = if (melee) action[0] else 0
            if (mv != lastNotedMove) {
                lastNotedMove = mv
                Extras.note("tactics: " + MOVE_NAMES[mv] + (if (recordedExplore == 1) " (trying)" else "") +
                    " at %.1f".format(java.util.Locale.ROOT, dist))
            }
            if (melee && action[2] == 1 && p.onGround) jumpTicks = 2 // jump in
        }
        if (!melee || action[0] == 0) return release() // the bot's own fighting has the keys
        engaged = true
        val landed = opp[0].hurt > opp[1].hurt
        val taken = self[0].hurt > self[1].hurt
        if (landed) when (action[1]) {
            1 -> { resetDelay = Tune.i("wtap_delay"); resetFwdOff = Tune.i("wtap_ticks") }            // W-tap
            2 -> { resetDelay = 0; resetBack = Tune.i("stap_ticks"); resetFwdOff = Tune.i("stap_ticks") } // S-tap
            3 -> if (self[0].item == 1) Mouse.rClick(Tune.i("blockhit_ms") - 20 + rng.nextInt(41))   // block-hit
            4 -> { resetDelay = 0; resetFwdOff = Tune.i("longwtap_ticks") }                           // long W-tap
        }
        if (taken && action[2] == 2) jumpResetIn = Tune.i("jumpreset_delay")                             // jump-reset
        if (jumpResetIn >= 0) { if (jumpResetIn == 0 && p.onGround) jumpTicks = 2; jumpResetIn-- }

        var fwd = false; var back = false; var left = false; var right = false
        when (action[0]) {
            1 -> fwd = true
            2 -> { fwd = true; left = true }
            3 -> { fwd = true; right = true }
            4 -> left = true
            5 -> right = true
            6 -> { back = true; left = (now / maxOf(Tune.i("back_strafe_switch"), 1)) % 2 == 0; right = !left }
            7 -> { back = true; left = true }
            8 -> { back = true; right = true }
            // 9: stand still (no keys)
        }
        if (resetDelay > 0) resetDelay--
        else if (resetFwdOff > 0) { fwd = false; resetFwdOff-- }
        if (resetBack > 0) { back = true; resetBack-- }
        var jump = jumpTicks > 0
        if (jumpTicks > 0) jumpTicks--
        if (fwd && p.onGround && WorldUtils.blockInFront(p, 1f, 0.5f) != Blocks.air) jump = true // hop what's in the way
        if (edges and 1 != 0) fwd = false   // never toward a drop
        if (edges and 2 != 0) back = false
        if (edges and 4 != 0) left = false
        if (edges and 8 != 0) right = false
        Mouse.holdFire = action[3] == 1
        Movement.learnedControl = true
        Movement.learnedKeys(fwd, back, left, right, jump, fwd)
        return true
    }

    private fun release(): Boolean {
        if (engaged) {
            engaged = false
            Mouse.holdFire = false
            resetFwdOff = 0; resetBack = 0; jumpTicks = 0; resetDelay = 0; jumpResetIn = -1
            if (Movement.learnedControl) Movement.learnedControl = false
        }
        return false
    }

    /**
     * The item choice (0 sword only, 1 rod, 2 bow) while the tactics decide items, else null (the bot's own rules).
     * The cast / shot comes on the decision tick only; between decisions it's 0 (don't start one).
     */
    fun itemNow(now: Int): Int? {
        if (!itemControlled) return null
        return if (now - itemDecisionTick <= 1) action[4] else 0
    }

    fun stop() {
        release(); lastDecision = -100; itemControlled = false; stickyLeft = 0; lastNotedMove = 0
        for (i in 0 until 5) recorded[i] = -1
        recordedExplore = 0
    }
}
