package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.utils.RandomUtils
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.entity.projectile.EntityArrow
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Arrows, both ways.
 *
 * Dodging: the original only swapped A/D every 1-2s while they held a bow. Now:
 *  - arrows already in the air from them are simulated (same physics as the game: 0.99 drag, 0.05 gravity); one
 *    that would hit gets dodged sideways, to the side that gets out of its line fastest
 *  - while they're drawing, the bot changes direction at a random moment around when a real player lets go
 *    (and every so often after), so a pre-aimed lead shot misses; the timing is different every draw
 *
 * Shooting: the original only shot when the angle between our look and theirs was 20-70 degrees, so someone running
 * straight away (looking the same way as us) never got shot. Now it shoots when they're actually getting away
 * (moving away from us, or looking away) at range, when they're low and out of sword range, and back at them in a
 * bow duel.
 */
object BowBrain {

    // ---- their draw
    private var drawStartTick = -1
    private var nextJukeTick = -1
    private var jukeDir = 0
    private var jukeUntil = 0L

    // ---- this opponent's draws: how long they hold before letting go (so the juke lands right before their release)
    private val drawLengths = ArrayList<Int>()
    private var wasDrawing = false
    private var drawBegan = -1

    // ---- incoming arrow
    private var dodgeDir = 0
    private var dodgeUntil = 0L
    private val dodged = HashSet<Int>()
    /** an arrow is about to hit us (Classic drops its own draw: drawing slows you to a crawl, no dodge possible) */
    @Volatile var arrowIncoming = false; private set
    // zig-zag while they draw: direction changes at uneven intervals, so they can't lead the shot
    private var zigDir = 0
    private var zigFlipTick = -1
    var arrowsSeen = 0; private set

    fun newMatch() {
        drawStartTick = -1
        nextJukeTick = -1
        jukeDir = 0
        jukeUntil = 0L
        dodgeDir = 0
        dodgeUntil = 0L
        dodged.clear()
        arrowIncoming = false; zigDir = 0; zigFlipTick = -1; arrowsSeen = 0
        drawLengths.clear()
        wasDrawing = false
        drawBegan = -1
    }

    /** Ticks they usually draw before releasing (median of this match's draws; full charge is 20). */
    private fun usualDraw(): Int {
        if (drawLengths.size < 2) return 20
        val s = drawLengths.sorted()
        return s[s.size / 2].coerceIn(6, 40)
    }

    /** Solid block where we'd step, or no ground under it (void / drop): don't dodge that way. */
    private fun blocked(me: EntityPlayer, sx: Double, sz: Double): Boolean {
        val w = DuckDueller.mc.theWorld ?: return false
        val x = me.posX + sx * 0.9
        val z = me.posZ + sz * 0.9
        val feet = net.minecraft.util.BlockPos(x, me.posY + 0.1, z)
        val head = feet.up()
        if (w.getBlockState(feet).block.material.isSolid || w.getBlockState(head).block.material.isSolid) return true
        for (d in 1..3) if (!w.isAirBlock(feet.down(d))) return false
        return true
    }

    /** Ticks until the arrow hits us if we move with (vx, vz) per tick from now (null = it misses). */
    private fun hitIfMoving(a: EntityArrow, me: EntityPlayer, mvx: Double, mvz: Double): Int? {
        var x = a.posX; var y = a.posY; var z = a.posZ
        var vx = a.motionX; var vy = a.motionY; var vz = a.motionZ
        for (t in 1..40) {
            x += vx; y += vy; z += vz
            vx *= 0.99; vy *= 0.99; vz *= 0.99; vy -= 0.05
            // strafing takes ~2 ticks to get up to speed
            val k = if (t <= 2) t * 0.5 * t / 2.0 else t - 1.0
            val ex = me.posX + mvx * k
            val ez = me.posZ + mvz * k
            val dx = x - ex
            val dz = z - ez
            if (dx * dx + dz * dz < 0.7 * 0.7 && y > me.posY - 0.2 && y < me.posY + 2.0) return t
            if (y < me.posY - 6) return null
        }
        return null
    }

    fun drawingAtUs(opp: EntityPlayer) = holdsBow(opp) && opp.isUsingItem

    private fun holdsBow(p: EntityPlayer): Boolean =
        p.heldItem != null && p.heldItem.unlocalizedName.lowercase().contains("bow")

    /** our right as a world x/z direction */
    private fun rightVec(me: EntityPlayer): DoubleArray {
        val yaw = Math.toRadians(me.rotationYaw.toDouble())
        return doubleArrayOf(-cos(yaw), -sin(yaw))
    }

    /**
     * Strafe for arrows this tick: -1 left, 1 right, 0 nothing to do. [current] is the side we're strafing now.
     */
    fun dodge(me: EntityPlayer, opp: EntityPlayer, current: Int): Int {
        val now = System.currentTimeMillis()

        // 1) an arrow of theirs that's going to hit us
        val world = DuckDueller.mc.theWorld
        arrowIncoming = false
        if (world != null) {
            for (e in world.loadedEntityList) {
                if (e !is EntityArrow) continue
                // theirs: the server names the shooter, or (if that didn't come through) it was born next to them
                val theirs = e.shootingEntity === opp || (e.shootingEntity == null && e.ticksExisted < 4 && e.getDistanceToEntity(opp) < 3.5f)
                if (!theirs || dodged.contains(e.entityId)) continue
                val speed = sqrt(e.motionX * e.motionX + e.motionY * e.motionY + e.motionZ * e.motionZ)
                if (speed < 0.3) continue // stuck in the ground / spent
                val hitIn = ticksUntilHit(e, me) ?: continue
                if (hitIn < 1) continue // too late to do anything
                dodged.add(e.entityId)
                arrowsSeen++
                arrowIncoming = true
                // try both sides (strafe ~0.2 blocks/tick): take the one it misses us on, by the most; never into a
                // wall or off an edge. Neither escapes: the side that buys the most time (it may graze past)
                val r = rightVec(me)
                var best = 0
                var bestScore = -1.0
                for (side in intArrayOf(1, -1)) {
                    val sx = r[0] * side; val sz = r[1] * side
                    if (blocked(me, sx, sz)) continue
                    val hit = hitIfMoving(e, me, sx * 0.2, sz * 0.2)
                    // a miss scores high; keeping the way we already go breaks ties (less of a tell)
                    var score = if (hit == null) 100.0 else hit.toDouble()
                    if (side == current) score += 0.5
                    if (score > bestScore) { bestScore = score; best = side }
                }
                if (best == 0) break
                dodgeDir = best
                dodgeUntil = now + RandomUtils.randomIntInRange(260, 420)
                DebugLog.event("arrow incoming, hits in $hitIn ticks: dodge ${if (dodgeDir > 0) "right" else "left"}")
                break
            }
        }
        if (dodged.size > 64) dodged.clear()
        if (now < dodgeUntil) return dodgeDir

        // 2) they're drawing: change direction right before they usually let go (learned from their draws this match;
        //    a full charge is 20 ticks), a little different every draw so it can't be timed
        val drawing = holdsBow(opp) && opp.isUsingItem
        if (drawing && !wasDrawing) drawBegan = me.ticksExisted
        if (!drawing && wasDrawing && drawBegan >= 0) {
            val len = me.ticksExisted - drawBegan
            if (len in 4..60) { drawLengths.add(len); if (drawLengths.size > 12) drawLengths.removeAt(0) }
        }
        wasDrawing = drawing
        if (drawing) {
            val t = me.ticksExisted
            if (drawStartTick == -1) {
                drawStartTick = t
                val early = best.spaghetcodes.duckdueller.learn.Tune.i("juke_early")
                nextJukeTick = t + (usualDraw() - early + RandomUtils.randomIntInRange(-1, 1)).coerceAtLeast(3)
            }
            if (t >= nextJukeTick) {
                jukeDir = when {
                    RandomUtils.randomDoubleInRange(0.0, 1.0) < 0.15 -> current // sometimes don't (unreadable)
                    current != 0 -> -current
                    else -> if (RandomUtils.randomBool()) 1 else -1
                }
                if (jukeDir != 0) {
                    val r = rightVec(me)
                    if (blocked(me, r[0] * jukeDir, r[1] * jukeDir)) jukeDir = -jukeDir // not into a wall / off an edge
                }
                jukeUntil = now + RandomUtils.randomIntInRange(250, 550)
                nextJukeTick = t + RandomUtils.randomIntInRange(7, 15)
            }
            if (now < jukeUntil && jukeDir != 0) return jukeDir
            // between jukes: keep changing direction at uneven intervals (a steady strafe is easy to lead)
            if (zigFlipTick < 0 || t >= zigFlipTick) {
                zigDir = when {
                    zigDir == 0 -> if (current != 0) current else if (RandomUtils.randomBool()) 1 else -1
                    else -> -zigDir
                }
                val r = rightVec(me)
                if (blocked(me, r[0] * zigDir, r[1] * zigDir)) zigDir = -zigDir
                zigFlipTick = t + RandomUtils.randomIntInRange(5, 13)
            }
            return zigDir
        } else {
            zigFlipTick = -1
            drawStartTick = -1
            if (now >= jukeUntil) jukeDir = 0
            if (now < jukeUntil && jukeDir != 0) return jukeDir
        }
        return 0
    }

    /** simulates the arrow; ticks until it passes through our body, or null if it misses */
    private fun ticksUntilHit(a: EntityArrow, me: EntityPlayer): Int? {
        var x = a.posX
        var y = a.posY
        var z = a.posZ
        var vx = a.motionX
        var vy = a.motionY
        var vz = a.motionZ
        // where we'll be if we keep moving like this
        val mvx = me.posX - me.prevPosX
        val mvz = me.posZ - me.prevPosZ
        for (t in 1..40) {
            x += vx
            y += vy
            z += vz
            vx *= 0.99
            vy *= 0.99
            vz *= 0.99
            vy -= 0.05
            val ex = me.posX + mvx * t
            val ez = me.posZ + mvz * t
            val dx = x - ex
            val dz = z - ez
            if (dx * dx + dz * dz < 0.9 * 0.9 && y > me.posY - 0.3 && y < me.posY + 2.1) return t
            if (y < me.posY - 6) return null
        }
        return null
    }

    /**
     * Whether to take a bow shot now (only called when not already using a projectile and arrows are left).
     * [distance] flat distance, [shots] arrows fired, [combo] our combo.
     */
    fun shouldShoot(me: EntityPlayer, opp: EntityPlayer, distance: Float): Boolean {
        val T = best.spaghetcodes.duckdueller.learn.Tune
        val endgame = T.i("bow_endgame") == 1 && opp.health <= T.p("bow_end_hp")
        if (distance < (if (endgame) T.p("bow_end_min").toFloat() else 7f) || distance > 40f) return false
        // their movement relative to us: positive = getting away
        val dx = opp.posX - me.posX
        val dz = opp.posZ - me.posZ
        val len = sqrt(dx * dx + dz * dz).coerceAtLeast(1e-4)
        val awaySpeed = ((opp.posX - opp.prevPosX) * dx + (opp.posZ - opp.prevPosZ) * dz) / len
        // are they looking away from us (back turned)?
        val oyaw = Math.toRadians(opp.rotationYaw.toDouble())
        val lookX = -sin(oyaw)
        val lookZ = cos(oyaw)
        val lookingAway = (lookX * dx + lookZ * dz) / len > 0.35
        val myClosing = ((me.posX - me.prevPosX) * dx + (me.posZ - me.prevPosZ) * dz) / len
        val oppHp = opp.health
        val running = awaySpeed > 0.08 || (lookingAway && awaySpeed > -0.02)

        val reason = when {
            // running away / kiting: we won't catch them in time
            endgame && myClosing < 0.2 -> "end game - they're low, bow them"
            running && distance >= 9f -> "running away"
            // low and out of sword range: finish them
            oppHp <= 12f && distance >= 9f && myClosing < 0.2 -> "low hp ${"%.0f".format(oppHp)}"
            oppHp <= 12f && running -> "low hp running"
            // bow duel: they're shooting at us from range, shoot back
            holdsBow(opp) && distance >= 14f -> "bow duel"
            else -> null
        } ?: return false
        DebugLog.event("bow: $reason (d=${"%.1f".format(distance)}, their hp=${"%.0f".format(oppHp)})")
        return true
    }
}
