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

    /** one eased step per game tick toward the original's rod aim point; top speed = the original's (2 steps a tick) */
    private fun rodStep(rotations: FloatArray, maxRotH: Float, maxRotV: Float, lookRand: Double) {
        val player = DuckDueller.mc.thePlayer
        if (player.ticksExisted == rodLastTick) return
        rodLastTick = player.ticksExisted
        flushPending()
        val ey = MathHelper.wrapAngleTo180_float(rotations[0] - player.rotationYaw)
        val ep = rotations[1] - player.rotationPitch
        aimError = kotlin.math.sqrt((ey * ey + ep * ep).toDouble()).toFloat()
        // a bit above the original's top speed, so the gentler start/finish still gets there in time
        var capH = maxRotH * 2.3f
        var capV = maxRotV * 2.3f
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

    fun leftClick() {
        if (best.spaghetcodes.duckdueller.bot.features.ThrowMatch.active) return
        if (DuckDueller.config?.autoClicker == false) return
        if (DuckDueller.bot?.toggled() == true && DuckDueller.mc.thePlayer != null && !DuckDueller.mc.thePlayer.isUsingItem) {
            DuckDueller.mc.thePlayer.swingItem()
            best.spaghetcodes.duckdueller.bot.HumanCheck.click()
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, true)
            if (DuckDueller.mc.objectMouseOver != null && DuckDueller.mc.objectMouseOver.entityHit != null) {
                DuckDueller.mc.playerController.attackEntity(DuckDueller.mc.thePlayer, DuckDueller.mc.objectMouseOver.entityHit)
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

    // ---- human click rhythm: a burst speed that drifts between min and max CPS, gaps scattered around it
    // (bell-shaped, not flat), now and then a slightly long gap (finger lift) or a quick double
    private var nextClickGap = 80L
    private var burstCps = 12.0
    private var burstLeft = 0
    private val gaussRng = java.util.Random()
    private fun humanClickGap(): Long {
        val minCPS = (DuckDueller.config?.minCPS ?: 10).toDouble()
        val maxCPS = (DuckDueller.config?.maxCPS ?: 14).toDouble().coerceAtLeast(minCPS)
        if (burstLeft <= 0) {
            burstLeft = RandomUtils.randomIntInRange(4, 12)
            val target = RandomUtils.randomDoubleInRange(minCPS, maxCPS)
            burstCps = (burstCps * 0.4 + target * 0.6).coerceIn(minCPS, maxCPS)
        }
        burstLeft--
        val mean = 1000.0 / burstCps
        var gap = mean + gaussRng.nextGaussian().coerceIn(-2.5, 2.5) * mean * 0.18
        val r = Math.random()
        if (r < 0.04) gap *= RandomUtils.randomDoubleInRange(1.4, 1.9)
        else if (r < 0.07) gap *= RandomUtils.randomDoubleInRange(0.6, 0.75)
        return gap.coerceIn(1000.0 / (maxCPS + 4.0), 260.0).toLong()
    }

    // ---- human aim: the crosshair rests on a spot on their body that wanders slowly (not dead centre, not
    // shaking every tick), gets there with an eased step that varies, sometimes a little past on big turns
    private var aimOffYaw = 0.0
    private var aimOffPitch = 0.0
    private var aimOffTgtYaw = 0.0
    private var aimOffTgtPitch = 0.0
    private var aimOffTicks = 0
    private var lastAimYaw = 0f
    private var lastAimPitch = 0f
    private fun wanderOffset(lookRand: Double, dist: Float) {
        if (aimOffTicks-- <= 0) {
            aimOffTicks = RandomUtils.randomIntInRange(6, 18)
            // about +-1.4 deg at 3 blocks (stays on the hitbox), smaller further out
            val w = (1.4 * (3.0 / dist.coerceAtLeast(2.5f))).coerceIn(0.25, 1.6) + lookRand
            aimOffTgtYaw = RandomUtils.randomDoubleInRange(-w, w)
            aimOffTgtPitch = RandomUtils.randomDoubleInRange(-w * 0.4, w * 1.2)
        }
        aimOffYaw += (aimOffTgtYaw - aimOffYaw) * 0.18
        aimOffPitch += (aimOffTgtPitch - aimOffPitch) * 0.18
    }

    private fun leftACFunc() {
        if (DuckDueller.bot?.toggled() == true && leftAC) {
            if (!DuckDueller.mc.thePlayer.isUsingItem) {
                val now = System.currentTimeMillis()
                if (now >= lastLeftClick + nextClickGap) {
                    leftClick()
                    lastLeftClick = now
                    nextClickGap = humanClickGap()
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

                val lookRand = (DuckDueller.config?.lookRand ?: 0).toDouble()
                val distNow = EntityUtils.getDistanceNoY(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent()!!)
                val humanAim = !_runningAway && !_usingPotion && !_usingProjectile
                var dyaw: Float
                var dpitch: Float
                if (humanAim) {
                    wanderOffset(lookRand, distNow)
                    dyaw = (MathHelper.wrapAngleTo180_float(rotations[0] - DuckDueller.mc.thePlayer.rotationYaw) + aimOffYaw).toFloat()
                    dpitch = ((rotations[1] - DuckDueller.mc.thePlayer.rotationPitch) + aimOffPitch).toFloat()
                } else {
                    dyaw = ((rotations[0] - DuckDueller.mc.thePlayer.rotationYaw) + RandomUtils.randomDoubleInRange(-lookRand, lookRand)).toFloat()
                    dpitch = ((rotations[1] - DuckDueller.mc.thePlayer.rotationPitch) + RandomUtils.randomDoubleInRange(-lookRand, lookRand)).toFloat()
                }

                val factor = when (distNow) {
                    in 0f..10f -> 1.0f
                    in 10f..20f -> 0.6f
                    in 20f..30f -> 0.4f
                    else -> 0.2f
                }

                aimError = kotlin.math.sqrt((dyaw * dyaw + dpitch * dpitch).toDouble()).toFloat()

                val rodSmooth = (rodAiming || System.currentTimeMillis() < rodSettleUntil) && !_runningAway && !_usingPotion

                val maxRotH = (DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * factor
                val maxRotV = (DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * factor

                if (rodSmooth) {
                    rodStep(rotations, maxRotH, maxRotV, lookRand)
                    return
                }
                flushPending()
                rodLastTick = -1
                lastStepYaw = 0f
                lastStepPitch = 0f

                if (humanAim) {
                    // eased: a varying share of what's left, big turns sometimes slightly past the spot,
                    // and no sudden jump in turn speed from one tick to the next
                    val big = abs(dyaw) > 12f
                    val share = if (big && Math.random() < 0.3) RandomUtils.randomDoubleInRange(1.02, 1.12)
                                else RandomUtils.randomDoubleInRange(0.55, 0.85)
                    dyaw *= share.toFloat()
                    dpitch *= RandomUtils.randomDoubleInRange(0.5, 0.8).toFloat()
                    val accH = abs(lastAimYaw) + maxRotH * 0.7f
                    val accV = abs(lastAimPitch) + maxRotV * 0.7f
                    if (abs(dyaw) > accH) dyaw = kotlin.math.sign(dyaw) * accH
                    if (abs(dpitch) > accV) dpitch = kotlin.math.sign(dpitch) * accV
                    // tiny corrections a hand wouldn't make are skipped half the time
                    if (abs(dyaw) < 0.08f && Math.random() < 0.5) dyaw = 0f
                    if (abs(dpitch) < 0.06f && Math.random() < 0.5) dpitch = 0f
                }

                if (abs(dyaw) > maxRotH) {
                    dyaw = if (dyaw > 0) {
                        maxRotH
                    } else {
                        -maxRotH
                    }
                }

                if (abs(dpitch) > maxRotV) {
                    dpitch = if (dpitch > 0) {
                        maxRotV
                    } else {
                        -maxRotV
                    }
                }

                lastAimYaw = dyaw
                lastAimPitch = dpitch
                // through the same call real mouse movement uses
                DuckDueller.mc.thePlayer.setAngles(dyaw / 0.15f, -dpitch / 0.15f)
            }
        }
    }

}