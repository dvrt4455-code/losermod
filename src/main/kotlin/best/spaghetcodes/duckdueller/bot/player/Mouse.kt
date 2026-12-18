package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.utils.EntityUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.settings.KeyBinding
import net.minecraft.util.MathHelper
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent
import net.minecraftforge.fml.common.gameevent.TickEvent
import kotlin.math.abs

object Mouse {

    private var leftAC = false
    var rClickDown = false

    private var tracking = false

    private var _usingProjectile = false
    private var _usingPotion = false
    private var _runningAway = false

    private var leftClickDur = 0

    private var lastLeftClick = 0L

    private var runningRotations: FloatArray? = null

    private var splashAim = 0.0

    // how far the camera is from its target, and whether a rod is being aimed
    @Volatile var aimError = 0f
    @Volatile var rodAiming = false

    // ---- rods (any distance): same aim point, same top speed, same cast timing as the original, but not
    // snappy. the original jumps the camera a fixed amount twice a tick (a constant-speed jump up to the lead point,
    // then a jump back down after the cast). here: one step per game tick that starts gently, gets smaller as it
    // arrives, and is spread smoothly over the rendered frames; after the cast it eases back down to their body
    @Volatile var rodSettleUntil = 0L
    /** just back on the sword from a close rod: get the crosshair back on their body fast */
    @Volatile var swordSnapUntil = 0L
    // relaxed aim at range
    private var looseCorrecting = false
    private var looseOffYaw = 0f
    private var looseOffPitch = 0f

    private var rodLastTick = -1
    private var lastStepYaw = 0f
    private var lastStepPitch = 0f
    @Volatile private var pendingYaw = 0f
    @Volatile private var pendingPitch = 0f
    private var lastFrameNs = 0L

    private fun flushPending() {
        val p = DuckDueller.mc.thePlayer ?: return
        if (pendingYaw != 0f || pendingPitch != 0f) {
            p.rotationYaw += pendingYaw
            p.rotationPitch = (p.rotationPitch + pendingPitch).coerceIn(-90f, 90f)
            pendingYaw = 0f
            pendingPitch = 0f
        }
    }

    /** spreads the rod step over the frames of the tick (~45ms), so it glides instead of jumping */
    @SubscribeEvent
    fun onRender(ev: TickEvent.RenderTickEvent) {
        if (ev.phase != TickEvent.Phase.START) return
        val now = System.nanoTime()
        val dt = (now - lastFrameNs) / 1_000_000_000.0f
        lastFrameNs = now
        val p = DuckDueller.mc.thePlayer ?: return
        if (clipClicking() && DuckDueller.mc.theWorld != null) clipClick()
        if (pendingYaw == 0f && pendingPitch == 0f) return
        if (dt <= 0f || dt > 0.1f) return
        val f = (dt / 0.035f).coerceIn(0f, 1f)
        val sy = pendingYaw * f
        val sp = pendingPitch * f
        // setAngles is what real mouse movement uses (units of 0.15 degrees)
        p.setAngles(sy / 0.15f, -sp / 0.15f)
        pendingYaw -= sy
        pendingPitch -= sp
        if (abs(pendingYaw) < 0.01f) pendingYaw = 0f
        if (abs(pendingPitch) < 0.01f) pendingPitch = 0f
    }

    /**
     * Lead for the rod: where they'll be when the hook gets there. Counts the hook's flight (~1.4 blocks a tick) plus
     * our ping (the server throws the hook ~ping/2 late, and what we see of them is ~ping/2 old). Sideways only;
     * how much of the lead to use is tuned by the trainer (rod_lead).
     */
    /** Ticks the hook takes to fly this far: it leaves at ~1.5 blocks/tick and loses 8% a tick to drag (1.8 hook),
     *  so far casts take noticeably longer than a straight-line guess. */
    fun hookTicks(d: Double): Double {
        val f = 1.0 - d.coerceIn(0.5, 15.0) * 0.08 / 1.5
        return (Math.log(f.coerceAtLeast(0.05)) / Math.log(0.92)).coerceIn(1.0, 14.0)
    }

    private fun rodLeadYaw(): Float {
        val p = DuckDueller.mc.thePlayer ?: return 0f
        val o = DuckDueller.bot?.opponent() ?: return 0f
        val ping = best.spaghetcodes.duckdueller.learn.Ping.leadMs(p)
        // their sideways speed, smoothed over 2 ticks (a single tick of interpolated movement is jumpy)
        val n = strafeHist.size
        val vx = (if (n >= 3) (strafeHist[n - 1][0] - strafeHist[n - 3][0]) / 2.0 else o.posX - o.lastTickPosX).coerceIn(-0.45, 0.45)
        val vz = (if (n >= 3) (strafeHist[n - 1][1] - strafeHist[n - 3][1]) / 2.0 else o.posZ - o.lastTickPosZ).coerceIn(-0.45, 0.45)
        val dx = o.posX - p.posX; val dz = o.posZ - p.posZ
        val dist = kotlin.math.sqrt(dx * dx + dz * dz)
        var ticks = (hookTicks(dist) + ping.coerceIn(0, 400) / 50.0) *
            best.spaghetcodes.duckdueller.learn.Tune.p("rod_lead") * best.spaghetcodes.duckdueller.learn.Extras.leadMul
        // strafers turn around: lead only as far as they usually keep going one way (their typical run so far this
        // fight, minus how long this run has already lasted) - past that the lead would overshoot their switch
        if (!o.onGround) {
            // in the air there's next to no air control: their sideways path is locked until they land
            ticks = minOf(ticks, ticksToLand(o) + 2.0)
        } else {
            val left = (strafeRunAvg - strafeRunNow).coerceAtLeast(1.5)
            ticks = minOf(ticks, left)
        }
        val now = Math.toDegrees(kotlin.math.atan2(dz, dx))
        val then = Math.toDegrees(kotlin.math.atan2(dz + vz * ticks, dx + vx * ticks))
        return MathHelper.wrapAngleTo180_float((then - now).toFloat()).coerceIn(-25f, 25f)
    }

    /**
     * Vertical rod lead: if they're in the air (jumping, jump-resetting, knocked up), aim where their height will be
     * when the hook arrives, following real jump physics (gravity 0.08, drag 0.98 a tick) and assuming they land back
     * at the height they jumped from. On the ground: no change. Same flight + ping time and rod_lead share as sideways.
     */
    private fun rodLeadPitch(): Float {
        val p = DuckDueller.mc.thePlayer ?: return 0f
        val o = DuckDueller.bot?.opponent() ?: return 0f
        if (o.onGround) return 0f
        val ping = best.spaghetcodes.duckdueller.learn.Ping.leadMs(p)
        val dx = o.posX - p.posX; val dz = o.posZ - p.posZ
        val flat = kotlin.math.sqrt(dx * dx + dz * dz)
        if (flat < 1.0) return 0f
        val ticks = (hookTicks(flat) + ping.coerceIn(0, 400) / 50.0) *
            best.spaghetcodes.duckdueller.learn.Tune.p("rod_lead")
        var vy = (o.posY - o.lastTickPosY).coerceIn(-1.0, 0.6)
        var dy = 0.0
        var t = 0.0
        while (t < ticks) {
            val step = minOf(1.0, ticks - t)
            dy += vy * step
            vy = (vy - 0.08) * 0.98
            t += step
            if (dy < 0 && vy < 0) { dy = 0.0; break }   // back down where they took off
        }
        val eye = p.posY + p.eyeHeight
        val now = -Math.toDegrees(kotlin.math.atan2(o.posY + 1.0 - eye, flat))
        val then = -Math.toDegrees(kotlin.math.atan2(o.posY + dy + 1.0 - eye, flat))
        return (then - now).toFloat().coerceIn(-12f, 12f)
    }

    /** chosen per cast by Extras: use the learned rod aim this time? / was it used for the cast in the air */
    @Volatile var useLearnedRodAim = false
    private var wasRodAiming = false
    private var rodBlendUntil = 0L
    private var rodOffYaw = 0f
    private var rodOffPitch = 0f
    private const val RodBlendMs = 400f
    private var learnedAimBadTicks = 0
    private var learnedAimOffUntil = 0L
    /** a small per-cast variation so it never throws the exact same angle (picked when the rod comes out) */
    @Volatile var rodJitter = floatArrayOf(0f, 0f)
    @Volatile var rodAimLearnedNow = false

    /** Keep the rod's pitch on their body: the logs had casts 18-30 deg down at 5-6 blocks (into the ground in front
     *  of them) and none of those landed. The hook drops a little on the way, so the window sits that much higher;
     *  someone in the air gets more room below (they come down while it flies). */
    private fun rodPitchOnBody(pitch: Float): Float {
        val p = DuckDueller.mc.thePlayer ?: return pitch
        val o = DuckDueller.bot?.opponent() ?: return pitch
        val dx = o.posX - p.posX; val dz = o.posZ - p.posZ
        val flat = kotlin.math.sqrt(dx * dx + dz * dz)
        if (flat < 1.5) return pitch
        val t = hookTicks(flat)
        var drop = 0.0; var vy = 0.0
        for (i in 1..t.toInt()) { vy = (vy - 0.04) * 0.92; drop -= vy }
        val eye = p.posY + p.eyeHeight
        fun pitchTo(y: Double) = (-Math.toDegrees(kotlin.math.atan2(y - eye, flat))).toFloat()
        val low = pitchTo(o.posY + (if (o.onGround) 0.15 else -0.8) + drop)    // lowest aim (feet)
        val high = pitchTo(o.posY + 1.75 + drop)                                  // highest aim (head)
        return pitch.coerceIn(high, low)
    }

    /** Up close (2.5-4 blocks): aim the hook lower, at their legs - it gets there before a sidestep moves them out
     *  of the line (the body swings out first, the feet last). Tuned (rod_low, blocks below the usual aim point). */
    private fun closeRodDrop(): Float {
        val p = DuckDueller.mc.thePlayer ?: return 0f
        val o = DuckDueller.bot?.opponent() ?: return 0f
        val dx = o.posX - p.posX; val dz = o.posZ - p.posZ
        val flat = kotlin.math.sqrt(dx * dx + dz * dz)
        if (flat < 2.5 || flat > 4.0) return 0f
        val drop = best.spaghetcodes.duckdueller.learn.Tune.p("rod_low")
        if (drop <= 0.0) return 0f
        val eye = p.posY + p.eyeHeight
        val usual = -Math.toDegrees(kotlin.math.atan2(o.posY + 1.0 - eye, flat))
        val low = -Math.toDegrees(kotlin.math.atan2(o.posY + 1.0 - drop - eye, flat))
        return (low - usual).toFloat().coerceIn(0f, 14f)
    }

    /** one eased step per game tick toward the original's rod aim point; top speed = the original's (2 steps a tick) */
    /** Ticks until an airborne player is back down at the height they jumped from (jump physics). */
    fun ticksToLand(o: net.minecraft.entity.Entity): Double {
        var vy = (o.posY - o.lastTickPosY).coerceIn(-1.0, 0.6)
        var dy = 0.0
        for (t in 1..30) {
            dy += vy; vy = (vy - 0.08) * 0.98
            if (dy <= 0 && vy < 0) return t.toDouble()
        }
        return 30.0
    }

    /**
     * Sword aim against someone in the air (strafe-jumpers): their sideways path is locked until they land, so aim a
     * little ahead of where they're going (what we see is ~ping/2 old, plus the time our hit takes) instead of trailing.
     */
    private fun airLeadYaw(): Float {
        val p = DuckDueller.mc.thePlayer ?: return 0f
        val o = DuckDueller.bot?.opponent() ?: return 0f
        if (o.onGround) return 0f
        val dx = o.posX - p.posX; val dz = o.posZ - p.posZ
        if (dx * dx + dz * dz > 36.0) return 0f
        val ping = best.spaghetcodes.duckdueller.learn.Ping.leadMs(p)
        val vx = (o.posX - o.lastTickPosX).coerceIn(-0.5, 0.5)
        val vz = (o.posZ - o.lastTickPosZ).coerceIn(-0.5, 0.5)
        val t = (1.0 + ping.coerceIn(0, 300) / 100.0).coerceAtMost(ticksToLand(o)) *
            best.spaghetcodes.duckdueller.learn.Tune.p("air_lead")
        val now = Math.toDegrees(kotlin.math.atan2(dz, dx))
        val then = Math.toDegrees(kotlin.math.atan2(dz + vz * t, dx + vx * t))
        return MathHelper.wrapAngleTo180_float((then - now).toFloat()).coerceIn(-12f, 12f)
    }

    // ---- their strafing: positions of the last ticks, how long they keep going one way, how long this run has lasted
    private val strafeHist = ArrayList<DoubleArray>()
    @Volatile private var strafeRunAvg = 8.0
    @Volatile private var strafeRunNow = 0.0
    private var strafeSign = 0

    private fun trackStrafe() {
        val p = DuckDueller.mc.thePlayer ?: return
        val o = DuckDueller.bot?.opponent() ?: run { strafeHist.clear(); strafeRunAvg = 8.0; strafeRunNow = 0.0; strafeSign = 0; return }
        strafeHist.add(doubleArrayOf(o.posX, o.posZ))
        if (strafeHist.size > 6) strafeHist.removeAt(0)
        if (strafeHist.size < 2) return
        val a = strafeHist[strafeHist.size - 2]; val b = strafeHist[strafeHist.size - 1]
        val dx = o.posX - p.posX; val dz = o.posZ - p.posZ
        val d = kotlin.math.sqrt(dx * dx + dz * dz).coerceAtLeast(0.1)
        // sideways = across our line of sight to them
        val lat = ((b[0] - a[0]) * (-dz / d) + (b[1] - a[1]) * (dx / d))
        val sg = if (lat > 0.04) 1 else if (lat < -0.04) -1 else 0
        strafeRunNow += 1.0
        if (sg != 0 && strafeSign != 0 && sg != strafeSign) {
            // a switch: fold this run's length into the average (recent runs count more)
            strafeRunAvg = (strafeRunAvg * 0.7 + strafeRunNow.coerceIn(2.0, 40.0) * 0.3)
            strafeRunNow = 0.0
        }
        if (sg != 0) strafeSign = sg
    }

    private fun rodStep(rotations: FloatArray, maxRotH: Float, maxRotV: Float, lookRand: Double) {
        val player = DuckDueller.mc.thePlayer
        if (player.ticksExisted == rodLastTick) return
        rodLastTick = player.ticksExisted
        flushPending()
        val ey = MathHelper.wrapAngleTo180_float(rotations[0] - player.rotationYaw)
        val ep = rotations[1] - player.rotationPitch
        aimError = kotlin.math.sqrt((ey * ey + ep * ep).toDouble()).toFloat()
        // a bit above the original's top speed, so the gentler start/finish still gets there in time
        val aimSpeed = best.spaghetcodes.duckdueller.learn.Tune.p("aim_speed").toFloat()
        var capH = maxRotH * 2.3f * aimSpeed * RandomUtils.randomDoubleInRange(0.82, 1.12).toFloat()
        var capV = maxRotV * 2.3f * aimSpeed * RandomUtils.randomDoubleInRange(0.82, 1.12).toFloat()
        if (!rodAiming) {
            // coming back down after the cast: a bit slower
            capH *= 0.85f
            capV *= 0.8f
        }
        val noise = lookRand * 0.3
        // ease out: a random 80-92% of what's left; ease in: at most 80% of the top speed faster than last tick
        val ease = RandomUtils.randomDoubleInRange(0.8, 0.92).toFloat()
        var sy = (ey * ease + RandomUtils.randomDoubleInRange(-noise, noise).toFloat()).coerceIn(-capH, capH)
        var sp = (ep * ease * RandomUtils.randomDoubleInRange(0.93, 1.0).toFloat() + RandomUtils.randomDoubleInRange(-noise, noise).toFloat()).coerceIn(-capV, capV)
        val limH = abs(lastStepYaw) + capH * 0.8f
        val limV = abs(lastStepPitch) + capV * 0.8f
        if (abs(sy) > limH) sy = kotlin.math.sign(sy) * limH
        if (abs(sp) > limV) sp = kotlin.math.sign(sp) * limV
        lastStepYaw = sy
        lastStepPitch = sp
        pendingYaw = sy
        pendingPitch = sp
    }

    /** Off Hypixel only (the user's own server): the opponent, if our look ray hits their hitbox within the "Reach"
     * setting but past vanilla's 3.0. Null on any hypixel address, in singleplayer-less states, or at 3.0. */
    private fun extraReachTarget(): net.minecraft.entity.Entity? {
        val mc = DuckDueller.mc
        val reach = (DuckDueller.config?.reach ?: 3.0f).toDouble().coerceIn(3.0, 3.3)
        if (reach <= 3.0) return null
        // the real Hypixel domains only (hypixel.net and its subdomains), not any name that contains the word
        val host = (mc.currentServerData?.serverIP?.lowercase() ?: "").substringBefore(':').trimEnd('.')
        if (host == "hypixel.net" || host.endsWith(".hypixel.net") || host == "hypixel.io" || host.endsWith(".hypixel.io")) return null
        val p = mc.thePlayer ?: return null
        val o = DuckDueller.bot?.opponent() ?: return null
        val eye = p.getPositionEyes(1f)
        val look = p.getLook(1f)
        val end = eye.addVector(look.xCoord * reach, look.yCoord * reach, look.zCoord * reach)
        val border = o.collisionBorderSize.toDouble()
        val hit = o.entityBoundingBox.expand(border, border, border).calculateIntercept(eye, end) ?: return null
        return if (eye.distanceTo(hit.hitVec) <= reach) o else null
    }

    fun leftClick() {
        if (best.spaghetcodes.duckdueller.bot.features.ThrowMatch.active) return
        if (DuckDueller.config?.autoClicker == false) return
        if (DuckDueller.bot?.toggled() == true && DuckDueller.mc.thePlayer != null && !DuckDueller.mc.thePlayer.isUsingItem) {
            clickTimes.addLast(System.currentTimeMillis())
            while (clickTimes.size > 40) clickTimes.removeFirst()
            DuckDueller.mc.thePlayer.swingItem()
            best.spaghetcodes.duckdueller.bot.HumanCheck.click()
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, true)
            if (DuckDueller.mc.objectMouseOver != null && DuckDueller.mc.objectMouseOver.entityHit != null) {
                DuckDueller.mc.playerController.attackEntity(DuckDueller.mc.thePlayer, DuckDueller.mc.objectMouseOver.entityHit)
            } else {
                val target = extraReachTarget()
                if (target != null) DuckDueller.mc.playerController.attackEntity(DuckDueller.mc.thePlayer, target)
            }
        }
    }

    fun rClick(duration: Int) {
        if (best.spaghetcodes.duckdueller.bot.features.ThrowMatch.active) return
        if (DuckDueller.bot?.toggled() == true) {
            if (!rClickDown) {
                rClickDown()
                TimeUtils.setTimeout(this::rClickUp, duration)
            }
        }
    }

    fun startLeftAC() {
        if (best.spaghetcodes.duckdueller.bot.features.ThrowMatch.active) return
        if (DuckDueller.bot?.toggled() == true) {
            leftAC = true
        }
    }

    fun stopLeftAC() {
        // no need to check for toggled state here
        leftAC = false
    }

    fun startTracking() {
        tracking = true
    }

    fun stopTracking() {
        tracking = false
    }

    fun setUsingProjectile(proj: Boolean) {
        _usingProjectile = proj
    }

    fun isUsingProjectile(): Boolean {
        return _usingProjectile
    }

    fun setUsingPotion(potion: Boolean) {
        _usingPotion = potion
        if (!_usingPotion) {
            splashAim = 0.0
        }
    }

    fun isUsingPotion(): Boolean {
        return _usingPotion
    }

    fun setRunningAway(runningAway: Boolean) {
        _runningAway = runningAway
        runningRotations = null // make sure to clear this, otherwise running away gets buggy asf
    }

    fun isRunningAway(): Boolean {
        return _runningAway
    }

    /** Hit selecting (learned tactics): don't attack for now - let them swing first. */
    @Volatile var holdFire = false
    /** Entry jump crit (Plan): hold the swing while going up, so the first hit lands while falling. */
    @Volatile var critHold = false

    // ---- Clip Style clicking: timed to the frame (not the 50ms game tick, which rounds CPS down), with a human
    // rhythm: a centre CPS the trainer tunes (default 13, a bit above the clips), a pace that drifts during the
    // fight, spread on every gap, the odd double click and the odd short pause.
    private var nextClickAt = 0L
    private var pace = 1.0
    private var paceUntil = 0L
    private val rnd = java.util.Random()
    /** recent click times (for the lagback report) */
    val clickTimes = java.util.ArrayDeque<Long>()
    // learned from human swings by the trainer (active.json "click"): how irregular the gaps are, how often it pauses
    @Volatile var clickSpread = 0.16
    @Volatile var clickPause = 0.03

    private fun clickGap(now: Long): Long {
        if (now >= paceUntil) { pace = 1.0 + rnd.nextGaussian() * 0.07; paceUntil = now + 600 + rnd.nextInt(900) }
        val cps = (best.spaghetcodes.duckdueller.learn.Tune.p("cps") * pace).coerceIn(6.0, 22.0)
        var ms = 1000.0 / cps * (1.0 + rnd.nextGaussian() * clickSpread)
        val r = rnd.nextDouble()
        if (r < 0.05) ms = 25.0 + rnd.nextInt(30)                    // double click
        else if (r < 0.05 + clickPause) ms += 60.0 + rnd.nextInt(80) // tiny hesitation
        return ms.coerceIn(18.0, 240.0).toLong()
    }

    private fun clipClick() {
        val now = System.currentTimeMillis()
        if (DuckDueller.bot?.toggled() != true || !leftAC || holdFire || critHold || DuckDueller.mc.thePlayer?.isUsingItem != false) {
            nextClickAt = 0L
            return
        }
        if (nextClickAt == 0L || now - nextClickAt > 300) nextClickAt = now + rnd.nextInt(40)
        if (now >= nextClickAt) {
            leftClick()
            lastLeftClick = now
            nextClickAt += clickGap(now)
            if (nextClickAt < now) nextClickAt = now + clickGap(now)
        }
    }

    private fun clipClicking() = DuckDueller.config?.clipStyle == true && DuckDueller.config?.autoClicker != false

    private fun leftACFunc() {
        if (clipClicking()) { clipClick(); return }
        if (DuckDueller.bot?.toggled() == true && leftAC && !holdFire && !critHold) {
            if (!DuckDueller.mc.thePlayer.isUsingItem) {
                val minCPS = DuckDueller.config?.minCPS ?: 10
                val maxCPS = DuckDueller.config?.maxCPS ?: 14

                if (System.currentTimeMillis() >= lastLeftClick + (1000 / RandomUtils.randomIntInRange(minCPS, maxCPS))) {
                    leftClick()
                    lastLeftClick = System.currentTimeMillis()
                }
            }
        }
    }

    private fun rClickDown() {
        if (DuckDueller.bot?.toggled() == true) {
            rClickDown = true
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, true)
        }
    }

    fun rClickUp() {
        if (DuckDueller.bot?.toggled() == true) {
            rClickDown = false
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, false)
        }
    }

    @SubscribeEvent
    fun onTick(ev: TickEvent.ClientTickEvent) {
        if (ev.phase == TickEvent.Phase.START && DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true) trackStrafe()
        if (DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true) {
            if (leftAC) {
                leftACFunc()
            }

            if (leftClickDur > 0) {
                leftClickDur--
            } else if (DuckDueller.config?.autoClicker != false) {
                // (with the auto clicker off, leave the attack key alone so your own clicks aren't cut off)
                KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, false)
            }
        }
        if (DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true && tracking && DuckDueller.bot?.opponent() != null) {
            if (_runningAway) {
                _usingProjectile = false
            }
            var rotations = EntityUtils.getRotations(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent(), false)

            if (rotations != null) {
                if (_runningAway) {
                    if (runningRotations == null) {
                        runningRotations = rotations
                        runningRotations!![0] += 180 + RandomUtils.randomDoubleInRange(-5.0, 5.0).toFloat()
                    }
                    rotations = runningRotations!!
                }

                if (_usingPotion) {
                    if (splashAim == 0.0) {
                        splashAim = RandomUtils.randomDoubleInRange(80.0, 90.0)
                    }
                    rotations[1] = splashAim.toFloat()
                }

                // strafe-jumpers: lead their locked-in air path with the sword aim
                if (!_runningAway && !_usingPotion && !_usingProjectile && !rodAiming) rotations[0] += airLeadYaw()
                // sword up close: keep the pitch on their body (chest to head) - it drifted to 45-55 deg (their feet)
                if (!_runningAway && !_usingPotion && !_usingProjectile && !rodAiming && best.spaghetcodes.duckdueller.learn.Tune.i("close_pitch_clamp") == 1) {
                    val pl = DuckDueller.mc.thePlayer; val o = DuckDueller.bot?.opponent()
                    if (pl != null && o != null) {
                        val flat = Math.hypot(o.posX - pl.posX, o.posZ - pl.posZ)
                        if (flat in 0.8..3.5) {
                            val eye = pl.posY + pl.eyeHeight
                            val low = (-Math.toDegrees(kotlin.math.atan2(o.posY + 0.9 - eye, flat))).toFloat()
                            val high = (-Math.toDegrees(kotlin.math.atan2(o.posY + 1.8 - eye, flat))).toFloat()
                            rotations[1] = rotations[1].coerceIn(minOf(high, low), maxOf(high, low))
                        }
                    }
                }

                // the clip's rod: same smooth camera as the sword (no fast rod swing, no snap back after the cast) -
                // the target just shifts a little: small lead, kept on their body, the learned miss correction
                val steadyRod = best.spaghetcodes.duckdueller.learn.Tune.i("rod_steady") == 1
                val baseYaw = rotations[0]; val basePitch = rotations[1]
                val nowMsR = System.currentTimeMillis()
                // the rod just went away: don't jump the target back onto them - the rod's aim offset fades out over
                // ~0.4 s, so the camera drifts back instead of snapping
                if (wasRodAiming && !rodAiming) rodBlendUntil = nowMsR + RodBlendMs.toLong()
                wasRodAiming = rodAiming
                if (rodAiming && !steadyRod) { rodOffYaw = 0f; rodOffPitch = 0f }
                if (!rodAiming && nowMsR < rodBlendUntil && !_runningAway && !_usingPotion && !_usingProjectile) {
                    val f = ((rodBlendUntil - nowMsR).toFloat() / RodBlendMs).coerceIn(0f, 1f)
                    rotations[0] += rodOffYaw * f; rotations[1] += rodOffPitch * f
                }
                if (steadyRod && rodAiming && !_runningAway && !_usingPotion) {
                    rodAimLearnedNow = false
                    rotations[0] += rodLeadYaw().coerceIn(-3f, 3f)
                    rotations[1] = rodPitchOnBody(rotations[1])
                    val o = DuckDueller.bot?.opponent()
                    if (o != null) {
                        val fix = best.spaghetcodes.duckdueller.learn.Extras.rodAimFix(
                            Math.hypot(o.posX - DuckDueller.mc.thePlayer.posX, o.posZ - DuckDueller.mc.thePlayer.posZ))
                        rotations[0] += fix[0] + rodJitter[0]; rotations[1] += fix[1] + rodJitter[1]
                    }
                    rodOffYaw = rotations[0] - baseYaw; rodOffPitch = rotations[1] - basePitch
                }

                val lookRand = (DuckDueller.config?.lookRand ?: 0).toDouble()
                var dyaw = ((rotations[0] - DuckDueller.mc.thePlayer.rotationYaw) + RandomUtils.randomDoubleInRange(-lookRand, lookRand)).toFloat()
                var dpitch = ((rotations[1] - DuckDueller.mc.thePlayer.rotationPitch) + RandomUtils.randomDoubleInRange(-lookRand, lookRand)).toFloat()

                val factor = when (EntityUtils.getDistanceNoY(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent()!!)) {
                    in 0f..10f -> 1.0f
                    in 10f..20f -> 0.6f
                    in 20f..30f -> 0.4f
                    else -> 0.2f
                }

                aimError = kotlin.math.sqrt((dyaw * dyaw + dpitch * dpitch).toDouble()).toFloat()

                val rodSmooth = !steadyRod && (rodAiming || System.currentTimeMillis() < rodSettleUntil) && !_runningAway && !_usingPotion

                val maxRotH = (DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * factor
                val maxRotV = (DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * factor

                if (rodSmooth) {
                    // aim learned from players' casts that hooked (how far ahead, how high), when there is one
                    if (rodAiming && best.spaghetcodes.duckdueller.learn.Tune.i("rod_steady") == 1) {
                        // the clip's rod: the crosshair stays where the sword aim already has it (on their body), only a
                        // small lead - no big swing to a predicted point (it swung ~12 deg a tick and didn't land more)
                        rodAimLearnedNow = false
                        rotations[0] += rodLeadYaw().coerceIn(-3f, 3f)
                        rotations[1] = rodPitchOnBody(rotations[1])
                        // shifted by where its hooks have been going (left/right, short/over), plus a little variation
                        val o = DuckDueller.bot?.opponent()
                        if (o != null) {
                            val fix = best.spaghetcodes.duckdueller.learn.Extras.rodAimFix(
                                Math.hypot(o.posX - DuckDueller.mc.thePlayer.posX, o.posZ - DuckDueller.mc.thePlayer.posZ))
                            rotations[0] += fix[0] + rodJitter[0]; rotations[1] += fix[1] + rodJitter[1]
                        }
                    } else if (rodAiming) {
                        // the learned aim only while it lands at least as often as the calculated one (Extras keeps score)
                        val learned = if (useLearnedRodAim) best.spaghetcodes.duckdueller.learn.Learn.rodAim() else null
                        rodAimLearnedNow = learned != null
                        if (learned != null) { rotations[0] = learned[0]; rotations[1] = learned[1] }
                        else { rotations[0] += rodLeadYaw(); rotations[1] += rodLeadPitch() }
                        rotations[1] += closeRodDrop()
                        rotations[1] = rodPitchOnBody(rotations[1])
                    }
                    rodStep(rotations, maxRotH, maxRotV, lookRand)
                    return
                }
                flushPending()
                rodLastTick = -1
                lastStepYaw = 0f
                lastStepPitch = 0f

                if (nowMsR < rodBlendUntil && !_runningAway && !_usingPotion && !_usingProjectile) {
                    val k = RandomUtils.randomDoubleInRange(0.3, 0.45).toFloat()
                    val capH = minOf(maxRotH, 6f) * RandomUtils.randomDoubleInRange(0.8, 1.15).toFloat()
                    val capV = minOf(maxRotV, 4f) * RandomUtils.randomDoubleInRange(0.8, 1.15).toFloat()
                    DuckDueller.mc.thePlayer.rotationYaw += (dyaw * k).coerceIn(-capH, capH)
                    DuckDueller.mc.thePlayer.rotationPitch = (DuckDueller.mc.thePlayer.rotationPitch + (dpitch * k).coerceIn(-capV, capV)).coerceIn(-90f, 90f)
                    return
                }
                // back from a close rod and still off their body: a quick catch-up first (fast, still eased - not a snap)
                if (System.currentTimeMillis() < swordSnapUntil && aimError > 3f && !_runningAway && !_usingPotion && !_usingProjectile) {
                    val k = RandomUtils.randomDoubleInRange(0.55, 0.75).toFloat()
                    val cap = maxOf(maxRotH, 12f) * RandomUtils.randomDoubleInRange(0.85, 1.1).toFloat()
                    DuckDueller.mc.thePlayer.rotationYaw += (dyaw * k).coerceIn(-cap, cap)
                    DuckDueller.mc.thePlayer.rotationPitch = (DuckDueller.mc.thePlayer.rotationPitch + (dpitch * k).coerceIn(-cap, cap)).coerceIn(-90f, 90f)
                    return
                }
                // a model learned from real players aims in melee range (none yet / too far: the normal aim below)
                if (!_runningAway && !_usingPotion && !_usingProjectile) {
                    // the learned aim drifting well off them (14 deg medians in lost fights): drop to the plain smooth
                    // tracking for a second, then give it another go
                    val nowMs = System.currentTimeMillis()
                    val step = if (nowMs < learnedAimOffUntil) null else best.spaghetcodes.duckdueller.learn.Learn.aimStep()
                    if (step != null) {
                        learnedAimBadTicks = if (aimError > 6f) learnedAimBadTicks + 1 else 0
                        if (learnedAimBadTicks >= 4) {
                            learnedAimBadTicks = 0
                            learnedAimOffUntil = nowMs + 1000
                            best.spaghetcodes.duckdueller.learn.Extras.note("learned close aim %.1f deg off - plain tracking for 1s".format(aimError))
                        }
                    }
                    if (step != null && nowMs >= learnedAimOffUntil) {
                        DuckDueller.mc.thePlayer.rotationYaw += step[0]
                        DuckDueller.mc.thePlayer.rotationPitch = (DuckDueller.mc.thePlayer.rotationPitch + step[1]).coerceIn(-90f, 90f)
                        return
                    }
                }

                // far away (and no bow): look their general way like a person does, not a locked-on tracker. Let the
                // crosshair sit loosely; only when they've drifted clearly off, turn back toward roughly where they are
                // (eased, stopping a bit short), then relax again.
                val dist = EntityUtils.getDistanceNoY(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent()!!)
                if (DuckDueller.config?.relaxedFarAim != false && !_usingProjectile && !_usingPotion && !_runningAway &&
                    dist > (DuckDueller.config?.relaxedAimDistance ?: 8)) {
                    val tol = (6f + (dist - (DuckDueller.config?.relaxedAimDistance ?: 8)) * 0.8f).coerceIn(6f, 25f)
                    val ey = dyaw + looseOffYaw
                    val ep = dpitch + looseOffPitch
                    if (!looseCorrecting && (abs(ey) > tol || abs(ep) > tol * 1.6f)) {
                        looseCorrecting = true
                        // aim somewhere near them, not dead centre
                        looseOffYaw = RandomUtils.randomDoubleInRange(-tol * 0.35, tol * 0.35).toFloat()
                        looseOffPitch = RandomUtils.randomDoubleInRange(-tol * 0.3, tol * 0.5).toFloat()
                    }
                    if (looseCorrecting) {
                        val ty = dyaw + looseOffYaw
                        val tp = dpitch + looseOffPitch
                        if (abs(ty) < tol * 0.3f && abs(tp) < tol * 0.5f) {
                            looseCorrecting = false
                        } else {
                            val k = RandomUtils.randomDoubleInRange(0.12, 0.25).toFloat()
                            DuckDueller.mc.thePlayer.rotationYaw += (ty * k).coerceIn(-maxRotH, maxRotH)
                            DuckDueller.mc.thePlayer.rotationPitch += (tp * k).coerceIn(-maxRotV, maxRotV)
                        }
                    }
                    return
                }
                looseCorrecting = false

                // Clip Style: smooth camera, ease a share of the way each tick and cap the turn, no snaps
                if (DuckDueller.config?.clipStyle == true && !_runningAway && !_usingPotion) {
                    val k = RandomUtils.randomDoubleInRange(0.35, 0.55).toFloat()
                    val capH = minOf(maxRotH, 7f) * RandomUtils.randomDoubleInRange(0.8, 1.15).toFloat()
                    val capV = minOf(maxRotV, 4f) * RandomUtils.randomDoubleInRange(0.8, 1.15).toFloat()
                    DuckDueller.mc.thePlayer.rotationYaw += (dyaw * k).coerceIn(-capH, capH)
                    DuckDueller.mc.thePlayer.rotationPitch = (DuckDueller.mc.thePlayer.rotationPitch + (dpitch * k).coerceIn(-capV, capV)).coerceIn(-90f, 90f)
                    return
                }

                // the top speed varies a little tick to tick (a turn pinned at one exact value looks like a cap)
                val capYaw = maxRotH * RandomUtils.randomDoubleInRange(0.85, 1.1).toFloat()
                val capPitch = maxRotV * RandomUtils.randomDoubleInRange(0.85, 1.1).toFloat()
                if (abs(dyaw) > capYaw) {
                    dyaw = if (dyaw > 0) {
                        capYaw
                    } else {
                        -capYaw
                    }
                }

                if (abs(dpitch) > capPitch) {
                    dpitch = if (dpitch > 0) {
                        capPitch
                    } else {
                        -capPitch
                    }
                }

                DuckDueller.mc.thePlayer.rotationYaw += dyaw
                DuckDueller.mc.thePlayer.rotationPitch += dpitch
            }
        }
    }

}