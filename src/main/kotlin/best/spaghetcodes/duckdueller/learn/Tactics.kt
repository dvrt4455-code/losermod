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
 * Every 3 ticks within fighting range it picks one option per head:
 *   move   push / push+strafe left / push+strafe right / hold+strafe left / hold+strafe right / back off
 *   hit    on the next hit it lands: keep pressing / W-tap / S-tap / block-hit / long W-tap (hit-select style)
 *   jump   stay grounded / jump in / jump-reset (jump the tick it gets hit: less knockback taken)
 *   click  attack / hold fire (hit selecting: let them swing first)
 *   rod    no / cast
 * The trainer learns, for the situation right now, how each option tends to turn out over the next 1.5 s (hits
 * landed minus taken) - from the bot's own fights, where it sometimes tries options out - and the bot picks the
 * best. Without a learned model ("explore" matches) it plays close to its usual style and tries something else now
 * and then, which is what the learning feeds on. Every decision is written into the match recording.
 */
object Tactics {
    val HEADS = intArrayOf(6, 5, 3, 2, 2)
    private const val DECIDE_EVERY = 3
    private val rng = Random()

    // the decision in force (and the one to write into the recording this tick: -1 = no decision this tick)
    private val action = IntArray(5)
    val recorded = IntArray(5) { -1 }
    var recordedExplore = 0; private set

    private var lastDecision = -100
    private var resetFwdOff = 0
    private var resetBack = 0
    private var jumpTicks = 0
    private var engaged = false

    private var net: ((DoubleArray) -> DoubleArray)? = null
    private var exploreMode = false
    private var epsilon = 0.05

    /** The learned decisions (null = none), or the explore policy (no model: usual style + trying things). */
    fun use(q: ((DoubleArray) -> DoubleArray)?, explore: Boolean) {
        net = q
        exploreMode = explore
        epsilon = if (explore) 0.3 else 0.05
    }

    fun active(): Boolean = (net != null || exploreMode) && DuckDueller.config?.learnedTactics != false &&
        // classic first (its kit: sword, rod, bow)
        DuckDueller.bot?.javaClass?.simpleName == "Classic"

    // ------------------------------------------------------------------ situation (keep identical to trainer.py)
    const val N_TAC = Learn.N_FEATURES + 24

    private fun wrap(a: Double): Double { var v = a % 360.0; if (v >= 180.0) v -= 360.0; if (v < -180.0) v += 360.0; return v }

    fun features(sl: List<Learn.Snap>, tl: List<Learn.Snap>, mode: Int, edges: Int): DoubleArray {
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
        return f
    }

    /** Edges next to us: 1 front, 2 back, 4 left, 8 right (a drop within 1.5 blocks). */
    fun edges(p: EntityPlayer): Int =
        (if (WorldUtils.airInFront(p, 1.5f)) 1 else 0) or (if (WorldUtils.airInBack(p, 1.5f)) 2 else 0) or
            (if (WorldUtils.airOnLeft(p, 1.5f)) 4 else 0) or (if (WorldUtils.airOnRight(p, 1.5f)) 8 else 0)

    // ------------------------------------------------------------------ deciding
    private fun bestOf(q: DoubleArray, from: Int, n: Int): Int {
        var b = 0; for (i in 1 until n) if (q[from + i] > q[from + b]) b = i
        return b
    }

    private fun decide(f: DoubleArray, botRuleRod: Boolean, rodPossible: Boolean) {
        val q = net?.invoke(f)
        var off = 0
        var explored = 0
        for (hd in 0 until 5) {
            val n = HEADS[hd]
            val greedy = when {
                q != null -> bestOf(q, off, n)
                // no model yet: the usual style (push, W-tap, grounded, attack, the bot's own rod rule)
                hd == 4 -> if (botRuleRod) 1 else 0
                hd == 1 -> 1
                else -> 0
            }
            var a = greedy
            if (rng.nextDouble() < epsilon) { a = rng.nextInt(n); if (a != greedy) explored = 1 }
            if (hd == 4 && !rodPossible) a = 0
            action[hd] = a
            off += n
        }
        for (hd in 0 until 5) recorded[hd] = action[hd]
        if (!rodPossible) recorded[4] = -1 // not a real choice: don't learn from it
        recordedExplore = explored
    }

    /**
     * Every tick in a match. Returns true while it drives the movement keys (in fighting range); false hands the
     * keys back to the bot's own fighting (approach, bow, rod pulls, potions...).
     */
    fun tick(p: EntityPlayer, self: List<Learn.Snap>, opp: List<Learn.Snap>, mode: Int, edges: Int, botRuleRod: Boolean): Boolean {
        for (i in 0 until 5) recorded[i] = -1
        recordedExplore = 0
        if (self.size < 2 || opp.size < 2) return release()
        val f = features(self, opp, mode, edges)
        val dist = f[2] * 6.0
        if (dist > 8.0 || Mouse.isUsingProjectile() || Mouse.isUsingPotion() || Mouse.isRunningAway()) return release()
        engaged = true
        val now = p.ticksExisted
        if (now - lastDecision >= DECIDE_EVERY) {
            lastDecision = now
            val rodPossible = dist in 3.0..10.0 && self[0].hook == 0
            decide(f, botRuleRod, rodPossible)
            if (action[2] == 1 && p.onGround) jumpTicks = 2 // jump in
        }
        val landed = opp[0].hurt > opp[1].hurt
        val taken = self[0].hurt > self[1].hurt
        if (landed) when (action[1]) {
            1 -> resetFwdOff = 2                                  // W-tap
            2 -> { resetBack = 2; resetFwdOff = 2 }               // S-tap
            3 -> if (self[0].item == 1) Mouse.rClick(60 + rng.nextInt(51)) // block-hit
            4 -> resetFwdOff = 5                                  // long W-tap
        }
        if (taken && action[2] == 2 && p.onGround) jumpTicks = 2 // jump-reset

        var fwd = false; var back = false; var left = false; var right = false
        when (action[0]) {
            0 -> fwd = true
            1 -> { fwd = true; left = true }
            2 -> { fwd = true; right = true }
            3 -> left = true
            4 -> right = true
            5 -> { back = true; left = (now / 15) % 2 == 0; right = !left }
        }
        if (resetFwdOff > 0) { fwd = false; resetFwdOff-- }
        if (resetBack > 0) { back = true; resetBack-- }
        var jump = jumpTicks > 0
        if (jumpTicks > 0) jumpTicks--
        // a block in the way: hop it
        if (fwd && p.onGround && WorldUtils.blockInFront(p, 1f, 0.5f) != Blocks.air) jump = true
        // never toward a drop
        if (edges and 1 != 0) fwd = false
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
            resetFwdOff = 0; resetBack = 0; jumpTicks = 0
            if (Movement.learnedControl) Movement.learnedControl = false
        }
        return false
    }

    /** This tick's rod choice while the tactics are deciding, else null (the bot's own rule). */
    fun rodNow(): Boolean? = if (engaged && lastDecision >= 0) (action[4] == 1 && recorded[4] == 1) else null

    fun stop() {
        release(); lastDecision = -100
        for (i in 0 until 5) recorded[i] = -1
        recordedExplore = 0
    }
}
