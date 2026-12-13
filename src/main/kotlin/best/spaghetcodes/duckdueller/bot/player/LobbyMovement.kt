package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import best.spaghetcodes.duckdueller.utils.WorldUtils
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent
import net.minecraftforge.fml.common.gameevent.TickEvent.ClientTickEvent
import java.util.Timer

object LobbyMovement {

    private var tickYawChange = 0f
    private var intervals: ArrayList<Timer?> = ArrayList()

    fun sumo() {
        /*val opt = RandomUtils.randomIntInRange(0, 1)
        when (opt) {
            0 -> sumo1()
            1 -> twerk()
        }*/
        sumo1()
    }

    fun stop() {
        wandering = false
        Movement.clearAll()
        tickYawChange = 0f
        intervals.forEach { it?.cancel() }
    }

    // ---- pre-match wandering (every mode but Sumo, which has its own): small random walks, strafes, jumps,
    // looking about, the odd crouch - like a player waiting for the match to start
    private var wandering = false
    private var segmentEnd = 0L
    private var wantYaw = 0f
    private var wantPitch = 0f
    private var lookChangeAt = 0L

    fun wander() {
        if (DuckDueller.mc.thePlayer == null) return
        stop()
        wandering = true
        segmentEnd = System.currentTimeMillis() + RandomUtils.randomIntInRange(300, 900) // a moment before moving
        wantYaw = DuckDueller.mc.thePlayer.rotationYaw
        wantPitch = RandomUtils.randomDoubleInRange(-5.0, 20.0).toFloat()
        lookChangeAt = 0L
    }

    private fun nextSegment() {
        Movement.clearAll()
        val r = RandomUtils.randomIntInRange(0, 99)
        when {
            r < 22 -> {} // stand still for a bit
            r < 50 -> { Movement.startForward(); if (RandomUtils.randomBool()) Movement.startSprinting() }
            r < 62 -> Movement.startBackward()
            r < 72 -> Movement.startLeft()
            r < 82 -> Movement.startRight()
            r < 92 -> { Movement.startForward(); Movement.singleJump(RandomUtils.randomIntInRange(100, 200)) }
            r < 96 -> Movement.singleJump(RandomUtils.randomIntInRange(80, 160))
            else -> Movement.startSneaking()
        }
        // now and then a strafe on top of walking forward
        if (Movement.forward() && RandomUtils.randomIntInRange(0, 99) < 25) {
            if (RandomUtils.randomBool()) Movement.startLeft() else Movement.startRight()
        }
        segmentEnd = System.currentTimeMillis() + RandomUtils.randomIntInRange(350, 1600)
    }

    private fun wanderTick() {
        val p = DuckDueller.mc.thePlayer ?: return
        val now = System.currentTimeMillis()
        if (now >= segmentEnd) nextSegment()
        if (now >= lookChangeAt) {
            // look somewhere new: usually a small turn, sometimes a big one
            wantYaw = p.rotationYaw + if (RandomUtils.randomIntInRange(0, 99) < 70)
                RandomUtils.randomDoubleInRange(-45.0, 45.0).toFloat() else RandomUtils.randomDoubleInRange(-160.0, 160.0).toFloat()
            wantPitch = RandomUtils.randomDoubleInRange(-12.0, 25.0).toFloat()
            lookChangeAt = now + RandomUtils.randomIntInRange(500, 2200)
        }
        // an edge (or nothing) just ahead while walking: stop and turn away from it
        if ((Movement.forward() || Movement.sprinting()) && WorldUtils.airInFront(p, 2f)) {
            Movement.stopForward(); Movement.stopSprinting()
            wantYaw = p.rotationYaw + 180f + RandomUtils.randomDoubleInRange(-30.0, 30.0).toFloat()
        }
        // smooth, slightly uneven turning
        val dy = net.minecraft.util.MathHelper.wrapAngleTo180_float(wantYaw - p.rotationYaw)
        val dp = wantPitch - p.rotationPitch
        val k = RandomUtils.randomDoubleInRange(0.08, 0.18).toFloat()
        p.rotationYaw += (dy * k).coerceIn(-12f, 12f)
        p.rotationPitch = (p.rotationPitch + (dp * k).coerceIn(-6f, 6f)).coerceIn(-90f, 90f)
    }

    private fun sumo1() {
        if (DuckDueller.mc.thePlayer != null) {
            var left = RandomUtils.randomBool()

            val speed = RandomUtils.randomDoubleInRange(3.0, 9.0).toFloat()

            tickYawChange = if (left) -speed else speed
            TimeUtils.setTimeout(fun () {
                Movement.startForward()
                Movement.startSprinting()
                TimeUtils.setTimeout(fun () {
                    Movement.startJumping()
                }, RandomUtils.randomIntInRange(400, 800))
                intervals.add(TimeUtils.setInterval(fun () {
                    tickYawChange = if (WorldUtils.airInFront(DuckDueller.mc.thePlayer, 7f)) {
                        if (WorldUtils.airInFront(DuckDueller.mc.thePlayer, 3f)) {
                            RandomUtils.randomDoubleInRange(if (left) 9.5 else -9.5, if (left) 13.0 else -13.0).toFloat()
                        } else RandomUtils.randomDoubleInRange(if (left) 4.5 else -4.5, if (left) 7.0 else -7.0).toFloat()
                    } else {
                        0f
                    }
                }, 0, RandomUtils.randomIntInRange(50, 100)))
                intervals.add(TimeUtils.setTimeout(fun () {
                    intervals.add(TimeUtils.setInterval(fun () {
                        left = !left
                    }, 0, RandomUtils.randomIntInRange(5000, 10000)))
                }, RandomUtils.randomIntInRange(5000, 10000)))
            }, RandomUtils.randomIntInRange(100, 250))
        }
    }

    private fun twerk() {
        intervals.add(TimeUtils.setInterval(
            fun () {
                if (Movement.sneaking()) {
                    Movement.stopSneaking()
                } else {
                    Movement.startSneaking()
                }
        }, RandomUtils.randomIntInRange(500, 900), RandomUtils.randomIntInRange(200, 500)))
    }

    /**
     * Start wandering as soon as we're in a game's waiting area: the "X has joined (n/2)!" chat line (ours
     * or the opponent's). (Waiting for the stats lookup of our own name, as before, often never happened.)
     */
    @SubscribeEvent
    fun onChat(ev: net.minecraftforge.client.event.ClientChatReceivedEvent) {
        val msg = ev.message.unformattedText
        if (msg.contains("The game starts in 1 second!") || msg.contains("Opponent:")) {
            if (wandering) stop()
            return
        }
        if (!msg.matches(Regex(".* has joined \\(./\\d+\\)!"))) return
        val bot = DuckDueller.bot ?: return
        if (!bot.toggled() || DuckDueller.config?.lobbyMovement != true) return
        if (bot is best.spaghetcodes.duckdueller.bot.bots.Sumo) return // Sumo has its own
        if (wandering) return
        DuckDueller.mc.addScheduledTask { if (StateManager.state != StateManager.States.PLAYING) wander() }
    }

    @SubscribeEvent
    fun onTick(ev: ClientTickEvent) {
        if (ev.phase == net.minecraftforge.fml.common.gameevent.TickEvent.Phase.START && wandering) {
            if (DuckDueller.bot?.toggled() != true || DuckDueller.mc.thePlayer == null ||
                StateManager.state == StateManager.States.PLAYING) stop()
            else wanderTick()
        }
        if (DuckDueller.bot?.toggled() == true && tickYawChange != 0f && DuckDueller.mc.thePlayer != null && StateManager.state != StateManager.States.PLAYING) {
            DuckDueller.mc.thePlayer.rotationYaw += tickYawChange
        }
    }

}