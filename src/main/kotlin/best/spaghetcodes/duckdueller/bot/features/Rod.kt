package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.HumanCheck
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.Minecraft

interface Rod {

    private val mc_: Minecraft
        get() = Minecraft.getMinecraft()

    fun useRod() {
        if (ThrowMatch.active) return
        // Clip Style: the quick flick from the clips, rod up for ~0.1-0.27s then straight back to the sword
        val quick = best.spaghetcodes.duckdueller.DuckDueller.config?.clipStyle == true
        Mouse.stopLeftAC()
        Mouse.setUsingProjectile(true)
        Mouse.rodAiming = true
        HumanCheck.rodStart(mc_.thePlayer)
        TimeUtils.setTimeout(fun () {
            Inventory.setInvItem("rod")
            HumanCheck.rodSwitched()
            TimeUtils.setTimeout(fun () {
                HumanCheck.rodCast(mc_.thePlayer, Mouse.aimError, false)
                val r = if (quick) best.spaghetcodes.duckdueller.learn.Tune.jit("rod_hold", 0.25) else RandomUtils.randomIntInRange(100, 200)
                Mouse.rClick(r)
                TimeUtils.setTimeout(fun () {
                    Mouse.setUsingProjectile(false)
                    Mouse.rodAiming = false
                    // ease back down to their body instead of snapping
                    Mouse.rodSettleUntil = System.currentTimeMillis() + RandomUtils.randomIntInRange(200, 300)
                }, RandomUtils.randomIntInRange(30, 70))
                TimeUtils.setTimeout(fun () {
                    if (mc_.thePlayer.heldItem != null && !mc_.thePlayer.heldItem.unlocalizedName.lowercase().contains("bow")) {
                        Inventory.setInvItem("sword")
                        HumanCheck.rodBack()
                    }
                    TimeUtils.setTimeout(fun () {
                        if (StateManager.state == StateManager.States.PLAYING) {
                            Mouse.startLeftAC()
                        }
                    }, if (quick) RandomUtils.randomIntInRange(30, 70) else RandomUtils.randomIntInRange(100, 150))
                }, r + if (quick) best.spaghetcodes.duckdueller.learn.Tune.jit("rod_back", 0.5) else RandomUtils.randomIntInRange(250, 400))
            }, if (quick) RandomUtils.randomIntInRange(30, 60) else RandomUtils.randomIntInRange(50, 90))
        }, RandomUtils.randomIntInRange(10, 30))
    }

}