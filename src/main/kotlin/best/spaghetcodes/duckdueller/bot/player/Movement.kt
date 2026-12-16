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
        KeyBinding.setKeyBindState(g.keyBindBack.keyCode, back && !backBlocked())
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
    fun backBlocked() = System.currentTimeMillis() < backBlockUntil && swordOut()
    /** every tick (Plan): watch how long S has been down with the sword out */
    fun backWatch() {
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