package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.settings.KeyBinding

object Movement {
    private var forward = false
    private var backward = false
    private var left = false
    private var right = false
    private var jumping = false
    private var sprinting = false
    private var sneaking = false

    /**
     * While a learned movement model drives (in a fight): the bot's own start/stop calls only remember what it
     * wants, and the model's keys are what's pressed. Switching it off presses what the bot wants again.
     */
    @Volatile var learnedControl = false
        set(v) {
            val was = field
            field = v
            if (was && !v) restore()
        }

    private fun key(kb: KeyBinding, state: Boolean) {
        if (!learnedControl) KeyBinding.setKeyBindState(kb.keyCode, state)
    }

    private fun restore() {
        val g = DuckDueller.mc.gameSettings
        KeyBinding.setKeyBindState(g.keyBindForward.keyCode, forward)
        KeyBinding.setKeyBindState(g.keyBindBack.keyCode, backward)
        KeyBinding.setKeyBindState(g.keyBindLeft.keyCode, left)
        KeyBinding.setKeyBindState(g.keyBindRight.keyCode, right)
        KeyBinding.setKeyBindState(g.keyBindJump.keyCode, jumping)
        KeyBinding.setKeyBindState(g.keyBindSprint.keyCode, sprinting)
    }

    /** The learned movement model's keys for this tick. */
    fun learnedKeys(fwd: Boolean, back: Boolean, l: Boolean, r: Boolean, jump: Boolean, sprint: Boolean) {
        if (!learnedControl) return
        val g = DuckDueller.mc.gameSettings
        KeyBinding.setKeyBindState(g.keyBindForward.keyCode, fwd)
        KeyBinding.setKeyBindState(g.keyBindBack.keyCode, back && !backBlocked() && wallAt(l, r) != 2)
        KeyBinding.setKeyBindState(g.keyBindLeft.keyCode, l)
        KeyBinding.setKeyBindState(g.keyBindRight.keyCode, r)
        KeyBinding.setKeyBindState(g.keyBindJump.keyCode, jump)
        KeyBinding.setKeyBindState(g.keyBindSprint.keyCode, sprint)
    }

    fun startForward() {
        if (DuckDueller.bot?.toggled() == true) { // need to do this because the type is Boolean? so it could be null
            forward = true
            key(DuckDueller.mc.gameSettings.keyBindForward, true)
        }
    }

    fun stopForward() {
        if (DuckDueller.bot?.toggled() == true) {
            forward = false
            key(DuckDueller.mc.gameSettings.keyBindForward, false)
        }
    }

    // With the sword out: backing out is fine for a moment (an S-tap, a step out after a hit), never for seconds
    // while swinging at air. After ~0.55 s of S with the sword it's let go and held off for a while.
    private var backSince = 0L
    @Volatile private var backBlockUntil = 0L
    private fun swordOut() = DuckDueller.mc.thePlayer?.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true
    fun backBlocked() = (System.currentTimeMillis() < backBlockUntil && swordOut()) || System.currentTimeMillis() < wallBlockUntil

    // ---- never walk backwards into blocks: check where the keys actually take us (back, back-left, back-right)
    @Volatile private var wallBlockUntil = 0L
    private fun solidAt(x: Double, y: Double, z: Double): Boolean {
        val w = DuckDueller.mc.theWorld ?: return false
        val st = w.getBlockState(net.minecraft.util.BlockPos(x, y, z))
        return st.block.material.blocksMovement()
    }
    /** a block in the direction back(+left/right) takes us, within ~1.3 blocks: 0 = clear, 1 = a step we can hop, 2 = wall */
    private fun wallAt(l: Boolean, r: Boolean): Int {
        val p = DuckDueller.mc.thePlayer ?: return 0
        val yaw = Math.toRadians(p.rotationYaw.toDouble())
        val fx = -Math.sin(yaw); val fz = Math.cos(yaw)          // forward
        val rx = -Math.cos(yaw); val rz = -Math.sin(yaw)         // right (D)
        var dx = -fx; var dz = -fz
        if (l) { dx -= rx; dz -= rz }
        if (r) { dx += rx; dz += rz }
        val n = Math.hypot(dx, dz).coerceAtLeast(0.01); dx /= n; dz /= n
        var worst = 0
        for (k in doubleArrayOf(0.7, 1.3)) {
            val x = p.posX + dx * k; val z = p.posZ + dz * k
            val feet = solidAt(x, p.posY + 0.5, z); val head = solidAt(x, p.posY + 1.5, z)
            val above = solidAt(x, p.posY + 2.5, z)
            val v = if (head || (feet && above)) 2 else if (feet) 1 else 0
            worst = maxOf(worst, v)
        }
        return worst
    }
    /** every tick: walking backwards into a block -> hop a single step, slide to an open side, or stop backing */
    private fun wallGuard() {
        val g = DuckDueller.mc.gameSettings
        val p = DuckDueller.mc.thePlayer ?: return
        if (!g.keyBindBack.isKeyDown) return
        val l = g.keyBindLeft.isKeyDown; val r = g.keyBindRight.isKeyDown
        when (wallAt(l, r)) {
            0 -> return
            1 -> if (p.onGround) { singleJump(120); return }
            else -> {}
        }
        // a wall where the keys take us: stop backing for a moment (the strafe keys stay, sliding along it is fine)
        backward = false
        KeyBinding.setKeyBindState(g.keyBindBack.keyCode, false)
        wallBlockUntil = System.currentTimeMillis() + 500
        best.spaghetcodes.duckdueller.learn.Extras.note("wall behind - stop backing")
    }
    /** every tick (Plan): watch how long S has been down with the sword out */
    fun backWatch() {
        wallGuard()
        val g = DuckDueller.mc.gameSettings
        val now = System.currentTimeMillis()
        if (g.keyBindBack.isKeyDown && swordOut()) {
            if (backSince == 0L) backSince = now
            if (now - backSince > 550) {
                backBlockUntil = now + 900
                backward = false
                KeyBinding.setKeyBindState(g.keyBindBack.keyCode, false)
                backSince = 0L
            }
        } else backSince = 0L
    }

    fun startBackward() {
        if (backBlocked()) return
        if (wallAt(left, right) == 2) { wallBlockUntil = System.currentTimeMillis() + 400; return }
        if (DuckDueller.bot?.toggled() == true) {
            backward = true
            key(DuckDueller.mc.gameSettings.keyBindBack, true)
        }
    }

    fun stopBackward() {
        if (DuckDueller.bot?.toggled() == true) {
            backward = false
            key(DuckDueller.mc.gameSettings.keyBindBack, false)
        }
    }

    fun startLeft() {
        if (DuckDueller.bot?.toggled() == true) {
            left = true
            key(DuckDueller.mc.gameSettings.keyBindLeft, true)
        }
    }

    fun stopLeft() {
        if (DuckDueller.bot?.toggled() == true) {
            left = false
            key(DuckDueller.mc.gameSettings.keyBindLeft, false)
        }
    }

    fun startRight() {
        if (DuckDueller.bot?.toggled() == true) {
            right = true
            key(DuckDueller.mc.gameSettings.keyBindRight, true)
        }
    }

    fun stopRight() {
        if (DuckDueller.bot?.toggled() == true) {
            right = false
            key(DuckDueller.mc.gameSettings.keyBindRight, false)
        }
    }

    fun startJumping() {
        if (DuckDueller.bot?.toggled() == true) {
            jumping = true
            key(DuckDueller.mc.gameSettings.keyBindJump, true)
        }
    }

    fun stopJumping() {
        if (DuckDueller.bot?.toggled() == true) {
            jumping = false
            key(DuckDueller.mc.gameSettings.keyBindJump, false)
        }
    }

    fun startSprinting() {
        if (DuckDueller.bot?.toggled() == true) {
            sprinting = true
            key(DuckDueller.mc.gameSettings.keyBindSprint, true)
        }
    }

    fun stopSprinting() {
        if (DuckDueller.bot?.toggled() == true) {
            sprinting = false
            key(DuckDueller.mc.gameSettings.keyBindSprint, false)
        }
    }

    fun startSneaking() {
        if (DuckDueller.bot?.toggled() == true) {
            sneaking = true
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindSneak.keyCode, true)
        }
    }

    fun stopSneaking() {
        if (DuckDueller.bot?.toggled() == true) {
            sneaking = false
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindSneak.keyCode, false)
        }
    }

    fun singleJump(holdDuration: Int) {
        startJumping()
        TimeUtils.setTimeout(this::stopJumping, holdDuration)
    }

    fun clearAll() {
        stopForward()
        stopBackward()
        stopLeft()
        stopRight()
        stopJumping()
        stopSprinting()
        stopSneaking()
    }

    fun clearLeftRight() {
        stopLeft()
        stopRight()
    }

    fun swapLeftRight() {
        if (left) {
            stopLeft()
            startRight()
        } else if (right) {
            stopRight()
            startLeft()
        }
    }

    fun forward(): Boolean {
        return forward
    }

    fun backward(): Boolean {
        return backward
    }

    fun left(): Boolean {
        return left
    }

    fun right(): Boolean {
        return right
    }

    fun jumping(): Boolean {
        return jumping
    }

    fun sprinting(): Boolean {
        return sprinting
    }

    fun sneaking(): Boolean {
        return sneaking
    }

}