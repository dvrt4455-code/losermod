package best.spaghetcodes.duckdueller.bot.bots

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.BotBase
import best.spaghetcodes.duckdueller.bot.features.Bow
import best.spaghetcodes.duckdueller.bot.features.BowBrain
import best.spaghetcodes.duckdueller.bot.features.MeleeBrain
import best.spaghetcodes.duckdueller.bot.features.MovePriority
import best.spaghetcodes.duckdueller.bot.features.Rod
import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.*
import net.minecraft.init.Blocks
import net.minecraft.util.Vec3

class Classic : BotBase("/play duels_classic_duel"), Bow, Rod, MovePriority {

    private var rodStillSide = if (RandomUtils.randomBool()) 1 else -1
    // movement flow: not one move all game. Every ~0.8-2 s pick how to move: circle-strafe, head on (straight at
    // them, no A/D) or zig-zag (short A/D swaps), weighted by what's going on. Dodges / edges / arrows still win.
    // rod tempo: ~2.3/s is a base, not a metronome - stretches of fast rods and slower ones, re-picked every 1.5-3 s
    private var rodTempo = 1.0
    private var rodTempoUntil = 0L
    private var moveMode = 0              // 0 strafe, 1 head on, 2 zig-zag
    private var moveModeUntil = 0L
    private var zigSide = 1
    private var zigTicks = 0
    private val moveModeNames = arrayOf("strafe", "head on", "zig-zag")
    private fun tempoNow(): Double {
        val T = best.spaghetcodes.duckdueller.learn.Tune
        if (T.i("rod_tempo") == 0) return 1.0
        val now = System.currentTimeMillis()
        if (now >= rodTempoUntil) {
            rodTempo = T.p("tempo_min") + Math.random() * (T.p("tempo_max") - T.p("tempo_min"))
            rodTempoUntil = now + RandomUtils.randomIntInRange(1500, 3000)
        }
        return rodTempo
    }

    override fun getName(): String {
        return "Classic"
    }

    init {
        setStatKeys(
            mapOf(
                "wins" to "player.stats.Duels.classic_duel_wins",
                "losses" to "player.stats.Duels.classic_duel_losses",
                "ws" to "player.stats.Duels.current_classic_winstreak",
            )
        )
    }

    var shotsFired = 0
    var maxArrows = 5

    override fun onGameStart() {
        MeleeBrain.newMatch()
        BowBrain.newMatch()
        nextBowAt = 0L
        steppingBack = false
        Movement.startSprinting()
        Movement.startForward()
        TimeUtils.setTimeout(Movement::startJumping, RandomUtils.randomIntInRange(400, 1200))
    }

    override fun onGameEnd() {
        shotsFired = 0
        Mouse.stopLeftAC()
        val i = TimeUtils.setInterval(Mouse::stopLeftAC, 100, 100)
        TimeUtils.setTimeout(fun () {
            i?.cancel()
            Mouse.stopTracking()
            Movement.clearAll()
            Combat.stopRandomStrafe()
        }, RandomUtils.randomIntInRange(200, 400))
    }

    var tapping = false
    private var lastHurtTime = 0
    private var jrWait = -1
    /** being comboed up close: strafe hard both ways, block between swings, hit back when they're in range */
    @Volatile var comboBreakTicks = 0
    private var comboBreakSide = 1
    fun comboBreak(ticks: Int) { comboBreakTicks = maxOf(comboBreakTicks, ticks) }
    private var jrTicks = 0
    private var hitFlipSide = 0
    private var hitFlipTicks = 0
    private var steppingBack = false
    private var nextBowAt = 0L
    private var nextClipRodAt = 0L
    private var backingOff = false
    private var openerSeen = 0L
    private var lastRodRangeDist = 99.0
    private var comboRodDone = false

    override fun onAttack() {
        val distance = EntityUtils.getDistanceNoY(mc.thePlayer, opponent())
        if (distance < 3) {
            if (mc.thePlayer != null && mc.thePlayer.heldItem != null) {
                val n = mc.thePlayer.heldItem.unlocalizedName.lowercase()
                if (n.contains("rod")) { // wait after hitting with the rod
                    val t = RandomUtils.randomIntInRange(230, 340)
                    Combat.wTap(t)
                    tapping = true
                    combo--
                    TimeUtils.setTimeout(fun () {
                        tapping = false
                    }, t)
                } else if (n.contains("sword")) {
                    // S-tap (the clips): a quick step back right after the hit so we don't run into their counter-swing,
                    // and the sprint resets for the next hit's knockback. Not into a wall / drop, not when they've turned.
                    val T = best.spaghetcodes.duckdueller.learn.Tune
                    val opp = opponent()
                    // blockhit: in a trade (they're facing us, sword up) block right after our hit lands - halves their
                    // counter-swing. Rolled before the s-tap, since blocking slows the step back.
                    if (T.i("blockhit_on") == 1 && opp != null && !EntityUtils.entityFacingAway(mc.thePlayer, opp) &&
                        (comboBreakTicks > 0 || RandomUtils.randomDoubleInRange(0.0, 1.0) < T.p("blockhit_rate"))) {
                        Mouse.rClick(T.jit("blockhit_ms", 0.3))
                    } else if (!tapping && opp != null && !EntityUtils.entityFacingAway(mc.thePlayer, opp) &&
                        best.spaghetcodes.duckdueller.learn.Plan.canStepBack() && RandomUtils.randomDoubleInRange(0.0, 1.0) < T.p("stap_close")) {
                        val t = T.jit("stap_ms", 0.25)
                        Movement.stopForward()
                        Combat.sTap(t)
                        tapping = true
                        TimeUtils.setTimeout(fun () {
                            tapping = false
                            Movement.startForward()
                        }, t + RandomUtils.randomIntInRange(10, 40))
                    } else if (RandomUtils.randomDoubleInRange(0.0, 1.0) < MeleeBrain.blockhitChance) {
                        // blockhit, but not every single hit and not always the same length
                        Mouse.rClick(RandomUtils.randomIntInRange(65, 120))
                    }
                }
            }
        } else {
            // w-tap most hits (length varies), sometimes a quick s-tap instead, sometimes neither
            val T = best.spaghetcodes.duckdueller.learn.Tune
            val bo = opponent()
            // blockhit on longer hits too (3+ blocks), alongside the w-tap - blocking doesn't touch the W key
            if (T.i("blockhit_on") == 1 && bo != null && mc.thePlayer?.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true &&
                !EntityUtils.entityFacingAway(mc.thePlayer, bo) && RandomUtils.randomDoubleInRange(0.0, 1.0) < T.p("blockhit_rate") * 0.7)
                TimeUtils.setTimeout(fun () { if (mc.thePlayer?.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true) Mouse.rClick(T.jit("blockhit_ms", 0.3)) }, RandomUtils.randomIntInRange(15, 45))
            val r = RandomUtils.randomDoubleInRange(0.0, 1.0)
            if (r < MeleeBrain.wTapChance) {
                val t = RandomUtils.randomIntInRange(65, 150)
                Combat.wTap(t)
                tapping = true
                TimeUtils.setTimeout(fun () {
                    tapping = false
                }, t)
            } else if (r < MeleeBrain.wTapChance + 0.08) {
                val t = RandomUtils.randomIntInRange(50, 90)
                Movement.stopForward()
                Combat.sTap(t)
                tapping = true
                TimeUtils.setTimeout(fun () {
                    tapping = false
                    Movement.startForward()
                }, t + RandomUtils.randomIntInRange(10, 40))
            }
        }
        if (combo >= 3) {
            Movement.clearLeftRight()
        }
    }

    override fun onTick() {
        var needJump = false
        val lowGround = if (mc.thePlayer != null && opponent() != null) {
            MeleeBrain.lowGround(mc.thePlayer, opponent()!!, EntityUtils.getDistanceNoY(mc.thePlayer, opponent()))
        } else 0
        if (mc.thePlayer != null) {
            // (we're the one below and they're close: stay on the low ground, don't hop up onto their level)
            if (WorldUtils.blockInFront(mc.thePlayer, 2f, 0.5f) != Blocks.air && mc.thePlayer.onGround && lowGround != 3) {
                needJump = true
                Movement.singleJump(RandomUtils.randomIntInRange(150, 250))
            }
        }
        if (opponent() != null && mc.theWorld != null && mc.thePlayer != null) {
            if (!mc.thePlayer.isSprinting) {
                Movement.startSprinting()
            }

            val distance = EntityUtils.getDistanceNoY(mc.thePlayer, opponent())

            // ---- jump reset + strafe switch on a sword hit up close (21% of the hp lost 05:35-05:43 came from the
            // 2nd+ hit of their combos). The jump is timed off our own client seeing the hit, so our delay doesn't
            // matter. Not while backing off (we want that distance), not vs bow / rod hits.
            run {
                val T = best.spaghetcodes.duckdueller.learn.Tune
                val me = mc.thePlayer; val o = opponent()!!
                val ht = me.hurtTime
                val newHit = ht > lastHurtTime && ht >= 8
                lastHurtTime = ht
                val swordHit = o.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true && distance < 4.5
                if (newHit && swordHit && !backingOff && !best.spaghetcodes.duckdueller.learn.Plan.eating() && !Mouse.isUsingProjectile()) {
                    if (T.i("jump_reset") == 1 && me.onGround && Math.random() < T.p("jump_reset_rate")) {
                        jrWait = RandomUtils.randomIntInRange(0, T.i("jump_reset_jitter"))
                        best.spaghetcodes.duckdueller.learn.Extras.note("jump reset")
                    }
                    if (T.i("hit_strafe_flip") == 1) {
                        hitFlipSide = if (Movement.left()) 1 else if (Movement.right()) -1 else (if (Math.random() < 0.5) -1 else 1)
                        hitFlipTicks = RandomUtils.randomIntInRange(4, 8)
                    }
                }
                if (jrWait >= 0) {
                    if (jrWait == 0) { jrTicks = 2; jrWait = -1 } else jrWait--
                }
                if (jrTicks > 0) { jrTicks--; needJump = true; Movement.startJumping(); if (!Movement.learnedControl) Movement.startForward() }
            }

            if (distance < (DuckDueller.config?.maxDistanceLook ?: 150)) {
                Mouse.startTracking()
            } else {
                Mouse.stopTracking()
            }

            // swing only when they're about in reach (a bit further with our delay, or while charging in) - not at air
            val swingRange = best.spaghetcodes.duckdueller.learn.Tune.p("swing_dist") + best.spaghetcodes.duckdueller.learn.Ping.extra() +
                (if (best.spaghetcodes.duckdueller.learn.Extras.rushing() || best.spaghetcodes.duckdueller.learn.Plan.phase != best.spaghetcodes.duckdueller.learn.Plan.Phase.OPENER) 0.6 else 0.0)
            if (distance < minOf((DuckDueller.config?.maxDistanceAttack ?: 10).toDouble(), swingRange)) {
                if (mc.thePlayer.heldItem != null && mc.thePlayer.heldItem.unlocalizedName.lowercase().contains("sword") && !best.spaghetcodes.duckdueller.learn.Plan.eating()) {
                    Mouse.startLeftAC()
                }
            } else {
                Mouse.stopLeftAC()
            }

            if (distance > 8.8) {
                if (opponent() != null && opponent()!!.heldItem != null && opponent()!!.heldItem.unlocalizedName.lowercase().contains("bow")) {
                    if (WorldUtils.blockInFront(mc.thePlayer, 2f, 0.5f) == Blocks.air) {
                        if (!EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!) && !needJump) {
                            Movement.stopJumping()
                        } else {
                            Movement.startJumping()
                        }
                    } else {
                        Movement.startJumping()
                    }
                } else {
                    Movement.startJumping()
                }
            } else {
                if (!needJump && !best.spaghetcodes.duckdueller.learn.Plan.critJumping()) {
                    Movement.stopJumping()
                }
            }

            val movePriority = arrayListOf(0, 0)
            var clear = false
            var randomStrafe = false

            // low ground: on the high ground up close, either step back so they have to climb to us, or drop
            // down onto them with a jump (falling hits crit)
            if (lowGround == 2) {
                Movement.stopForward()
                Movement.startBackward()
                steppingBack = true
            } else if (steppingBack) {
                Movement.stopBackward()
                steppingBack = false
            }
            if (lowGround == 1 && MeleeBrain.shouldDropJump(distance)) {
                Movement.singleJump(RandomUtils.randomIntInRange(90, 160))
            }

            // fight cycle (Plan): hold the opener distance instead of walking in; back out on a reset
            val plan = best.spaghetcodes.duckdueller.learn.Plan
            if (plan.backOff(distance) && lowGround != 2 && !Movement.learnedControl && !best.spaghetcodes.duckdueller.learn.Extras.rushing()) {
                Movement.stopForward(); Movement.startBackward(); backingOff = true
            } else if (backingOff) {
                Movement.stopBackward(); backingOff = false
            }
            if (lowGround == 2 || backingOff) {
                // stepping back (above)
            } else if (plan.holdOff(distance) && !best.spaghetcodes.duckdueller.learn.Extras.rushing()) {
                Movement.stopForward()
            } else if (distance < 1 || (distance < MeleeBrain.comboStopDist && combo >= 1)) {
                Movement.stopForward()
            } else {
                if (!tapping) {
                    Movement.startForward()
                }
            }

            if (distance < 1.5 && !best.spaghetcodes.duckdueller.learn.Plan.eating() && mc.thePlayer.heldItem != null && !mc.thePlayer.heldItem.unlocalizedName.lowercase().contains("sword")) {
                Inventory.setInvItem("sword")
                Mouse.rClickUp()
                Mouse.startLeftAC()
            }

            // when to rod: learned from when players cast (once there's a rod model), else the usual distances
            // learned tactics choose rod / bow / neither (classic), else the learned rod model, else the usual distances
            val itemChoice = best.spaghetcodes.duckdueller.learn.Learn.itemNow()
            val rodNow = if (itemChoice != null) itemChoice == 1
                else best.spaghetcodes.duckdueller.learn.Learn.rodNow() ?: (distance in 5.7..6.5 || distance in 9.0..9.5)
            // Clip Style: rod on a steady rhythm (~2 a second in the clips), at range and between sword trades
            val clip = DuckDueller.config?.clipStyle == true && itemChoice != 2
            val T = best.spaghetcodes.duckdueller.learn.Tune
            // never pull the rod when they'd be in sword range before it's back on the sword: the rod round trip is
            // ~6-7 ticks, so they must be at least 3 blocks + that many ticks of closing away (the logs showed nearly
            // half the hits taken were while holding the rod, from rods at 3-4.5 blocks)
            val op = opponent()!!
            val ux = (op.posX - mc.thePlayer.posX) / distance.coerceAtLeast(0.1f)
            val uz = (op.posZ - mc.thePlayer.posZ) / distance.coerceAtLeast(0.1f)
            val closing = -(((op.posX - op.lastTickPosX) - (mc.thePlayer.posX - mc.thePlayer.lastTickPosX)) * ux +
                ((op.posZ - op.lastTickPosZ) - (mc.thePlayer.posZ - mc.thePlayer.lastTickPosZ)) * uz)
            // Clip rhythm, close trades included - the one exception is the rod that lost the hits in the logs: up close
            // while they walk straight in (they reach us before the sword is back). Close is fine while they hold their
            // ground, strafe or back off.
            // rods miss: a close one costs sword time, so only take it when it's likely to land against how this
            // player is moving (their hit rate this match, strafing or not). At range a miss costs little.
            val lateral = Math.abs((op.posX - op.lastTickPosX) * -uz + (op.posZ - op.lastTickPosZ) * ux)
            val chance = best.spaghetcodes.duckdueller.learn.Extras.rodChance(lateral)
            // the rod's round trip (switch, cast, back) is ~5 ticks: the sword just has to be back before they're in reach.
            // (the old margin blocked every rod while both sprint in - exactly when the clips rod)
            val farEnough = distance >= 3.6 + closing.coerceAtLeast(0.0) * T.p("rod_trip")
            val rodSafe = distance >= T.p("rod_close_min") &&
                (farEnough || (closing <= T.p("rod_close_closing") && chance >= T.p("rod_close_minp")))
            val comboGoing = false
            // Closer than that only in the moments a close rod pays (each one switched on/off by the trainer, which keeps
            // a setting only if it wins more): they can't hit us back in time, or the rod keeps our combo going.
            val oyaw = Math.toRadians(op.rotationYaw.toDouble())
            val theirLookAtUs = (-Math.sin(oyaw) * -ux + Math.cos(oyaw) * -uz)       // 1 = looking straight at us
            val oppItem = op.heldItem?.unlocalizedName?.lowercase() ?: ""
            val rodded = op.fishEntity?.caughtEntity === mc.thePlayer
            val closeWindow = !plan.comboOn() && chance >= T.p("rod_close_minp") - 0.1 && distance in 2.4f..5.5f && (
                // our hit just knocked them back and they're flying away: the rod lands while they're still in reach but
                // being carried out of it (like the clips: hit, then rod straight away). Within a few ticks of our hit.
                // (now its own forced rod above: comboEndRod)
                // they're not holding a sword (rodding / bowing / eating): no hit coming back right away
                (T.i("rw_not_sword") == 1 && !oppItem.contains("sword") && distance >= 2.8f) ||
                // they're turned away from us
                (T.i("rw_turned") == 1 && theirLookAtUs < 0.35 && distance >= 2.8f) ||
                // their rod just hooked us: rod them straight back
                (T.i("rw_rodded_back") == 1 && rodded))
            val jumper = best.spaghetcodes.duckdueller.learn.Extras.airShare > 0.3
            val waitForJump = jumper && op.onGround && distance < 7f && T.i("rod_jump_wait") == 1
            // a new opener: look for the rod straight away instead of waiting out the last rod's gap
            if (plan.openerAt != openerSeen) { openerSeen = plan.openerAt; nextClipRodAt = 0L }
            // coming into rod range from further out: the first rod goes straight away
            if (lastRodRangeDist > T.p("rod_max") && distance <= T.p("rod_max")) nextClipRodAt = 0L
            lastRodRangeDist = distance.toDouble()
            // in a sword exchange up close / mid-combo: sword only. The rod comes out when the combo ends (below)
            val rhythm = plan.rhythmRods(op.health) && !plan.comboOn() && !plan.swordRange(distance)
            if (plan.ourHitAgo() == 0) comboRodDone = false
            // the combo ended the clip way (our hit carried them out of reach): rod them on the way out, straight away
            if (clip && !comboRodDone && plan.comboEndRod() && T.i("rw_after_hit") == 1 &&
                !Mouse.isUsingProjectile() && !best.spaghetcodes.duckdueller.bot.features.RodState.busy()) {
                comboRodDone = true
                plan.forceRod(); useRod()
                best.spaghetcodes.duckdueller.learn.Extras.note("combo over - rod them out")
                nextClipRodAt = System.currentTimeMillis() + maxOf(220, T.jit("rod_rhythm_close", 0.3))
            }
            // from 8+ blocks the hook takes too long at our delay (0 of 10 landed in the logs): only at someone running
            // straight at us, otherwise wait until they're closer
            // (rods at any range up to rod_max now: far ones used to miss because the rod was swapped away before the
            // hook got there - it's held out until it arrives now, see Rod)
            val farOk = true
            val clipRod = clip && farOk && plan.rodAllowed(distance) && !waitForJump && (rodSafe && !comboGoing && rhythm || closeWindow) && distance <= T.p("rod_max") && System.currentTimeMillis() >= nextClipRodAt &&
                mc.thePlayer.hurtTime < T.i("rod_hurt_max") && !best.spaghetcodes.duckdueller.learn.Extras.rushing()
            // the learned tactics chose the rod: no hand-written limits on it ("tac_free"), the model learns where it pays
            if (itemChoice == 1 && T.i("tac_free") == 1 && distance >= 2.0f && !Mouse.isUsingProjectile() &&
                !best.spaghetcodes.duckdueller.bot.features.RodState.busy()) {
                best.spaghetcodes.duckdueller.bot.features.RodState.learnedCast = true
                useRod()
                best.spaghetcodes.duckdueller.bot.features.RodState.learnedCast = false
            } else
            if ((rodNow && plan.rodAllowed(distance) && (rodSafe && !comboGoing && rhythm || closeWindow) || clipRod) && !EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!)) {
                if (!Mouse.isUsingProjectile() && !best.spaghetcodes.duckdueller.bot.features.RodState.busy()) {
                    useRod()
                    // gap until the next one: shorter at range, a little longer in close trades so hits still go in
                    nextClipRodAt = System.currentTimeMillis() + ((if (distance > 4.5 || plan.closeRodsLanding()) maxOf(160, T.jit("rod_rhythm_far", 0.3)) else maxOf(220, T.jit("rod_rhythm_close", 0.3))) *
                        // low odds only slow the close ones (a miss at range costs almost nothing); after a few misses
                        // the rhythm gets mixed up so it isn't a steady back-and-forth
                        (if (chance < 0.25 && distance <= 4.5) 2.0 else 1.0) * plan.gapMul(distance) * tempoNow()).toLong()
                }
            }

            if (combo >= 3 && distance >= 3.2 && mc.thePlayer.onGround) {
                Movement.singleJump(RandomUtils.randomIntInRange(100, 150))
            }

            // drawing the bow but they're coming in: drop it and fight (the clips never bow up close)
            // end game: they're low - finish them with the bow from closer (not at someone running at us)
            val oEnd = opponent()!!
            val endgame = T.i("bow_endgame") == 1 && oEnd.health <= T.p("bow_end_hp")
            val bowMin = if (endgame) T.p("bow_end_min").toFloat() else 9f
            if (mc.thePlayer.heldItem?.unlocalizedName?.lowercase()?.contains("bow") == true && Mouse.isUsingProjectile() && distance < (if (endgame) bowMin - 1.5f else 8f)) {
                cancelBow()
            }

            // bow: the original's cases, plus running away / low hp out of sword range / bow duel (BowBrain)
            // never in a close fight: not inside 9 blocks, not with a combo going, not within a second of landing a hit
            // ...and not at someone running at us who'll be in sword range before the arrow is drawn
            val o2 = opponent()!!
            val towardUs = ((o2.posX - o2.lastTickPosX) * (mc.thePlayer.posX - o2.posX) + (o2.posZ - o2.lastTickPosZ) * (mc.thePlayer.posZ - o2.posZ)) / distance.coerceAtLeast(0.1f)
            val canShoot = distance > bowMin && combo == 0 && ticksSinceHit > (if (endgame) 10 else 20) &&
                !(towardUs > (if (endgame) 0.1 else 0.15) && distance < 18) &&
                !Mouse.isUsingProjectile() && !best.spaghetcodes.duckdueller.learn.Plan.eating() &&
                (best.spaghetcodes.duckdueller.learn.Plan.phase == best.spaghetcodes.duckdueller.learn.Plan.Phase.OPENER ||
                    endgame && best.spaghetcodes.duckdueller.learn.Plan.phase == best.spaghetcodes.duckdueller.learn.Plan.Phase.RESET) &&
                !(BowBrain.drawingAtUs(opponent()!!) && distance < 25f) && shotsFired < maxArrows && System.currentTimeMillis() >= nextBowAt
            val bowNow = if (itemChoice != null) canShoot && itemChoice == 2
                else canShoot && combo < 2 && BowBrain.shouldShoot(mc.thePlayer, opponent()!!, distance)
            if (bowNow || (EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!) && distance in 12f..30f)) {
                if (canShoot) {
                    clear = true
                    useBow(distance, fun () {
                        shotsFired++
                        nextBowAt = System.currentTimeMillis() + RandomUtils.randomIntInRange(150, 650)
                    })
                } else {
                    clear = false
                    if (WorldUtils.leftOrRightToPoint(mc.thePlayer, Vec3(0.0, 0.0, 0.0))) {
                        movePriority[0] += 4
                    } else {
                        movePriority[1] += 4
                    }
                }
            } else {
                if (EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!)) {
                    if (WorldUtils.leftOrRightToPoint(mc.thePlayer, Vec3(0.0, 0.0, 0.0))) {
                        movePriority[0] += 4
                    } else {
                        movePriority[1] += 4
                    }
                } else {
                    if (distance in 15f..8f) {
                        randomStrafe = true
                    } else {
                        randomStrafe = false
                        if (opponent() != null && opponent()!!.heldItem != null && (opponent()!!.heldItem.unlocalizedName.lowercase().contains("bow") || opponent()!!.heldItem.unlocalizedName.lowercase().contains("rod"))) {
                            randomStrafe = true
                            if (distance < 15 && !needJump) {
                                Movement.stopJumping()
                            }
                        } else {
                            if (distance < 8) {
                                // away from their aim, but committed for a while, reacting late (and not always),
                                // with the odd pause / fake (see MeleeBrain)
                                val side = MeleeBrain.strafe(mc.thePlayer, MeleeBrain.awayFromTheirAim(mc.thePlayer, opponent()!!), true)
                                when (side) {
                                    -1 -> movePriority[0] += 5
                                    1 -> movePriority[1] += 5
                                    else -> clear = true
                                }
                            }
                        }
                    }
                }
            }

            // nothing preferred: the original pressed a random A/D every tick (jitter). hold planned steps instead
            if (!clear && !randomStrafe && movePriority[0] == movePriority[1]) {
                when (MeleeBrain.strafe(mc.thePlayer, 0, distance < 8)) {
                    -1 -> movePriority[0] += 1
                    1 -> movePriority[1] += 1
                    else -> clear = true
                }
            }

            // backing off: circle toward the open side instead of straight back (walls / edges), so it doesn't get pinned
            if (backingOff) {
                when (plan.circleSide()) {
                    -1 -> { clear = false; randomStrafe = false; movePriority[0] += 8 }
                    1 -> { clear = false; randomStrafe = false; movePriority[1] += 8 }
                }
            }

            // rodding: move the same way they strafe, so they stay steady on screen (like the clips); they're not
            // strafing -> stand still for the cast. Arrow / rod / anti-rush dodges below still win.
            if (Mouse.rodAiming || best.spaghetcodes.duckdueller.bot.features.RodState.busy()) {
                val o = opponent()!!
                val yawR = Math.toRadians(mc.thePlayer.rotationYaw.toDouble())
                val lat = (o.posX - o.lastTickPosX) * -Math.cos(yawR) + (o.posZ - o.lastTickPosZ) * -Math.sin(yawR)
                when {
                    lat > 0.05 -> { clear = false; randomStrafe = false; movePriority[1] += 9 }
                    lat < -0.05 -> { clear = false; randomStrafe = false; movePriority[0] += 9 }
                    distance < 7 -> {
                        // they're not strafing, but we're within 7: never a still target with the rod out - keep
                        // moving (the open side if there is one, else the way we were already going)
                        clear = false; randomStrafe = false
                        val side = plan.circleSide().let { if (it != 0) it else if (Movement.left()) -1 else if (Movement.right()) 1 else rodStillSide }
                        rodStillSide = side
                        if (side < 0) movePriority[0] += 9 else movePriority[1] += 9
                    }
                    else -> { clear = true; randomStrafe = false }
                }
            }

            // backing out after a hit: diagonally (S + the open side), never a straight line a sprinter just runs down
            plan.backOutSide().let { side ->
                if (side != 0 && backingOff) { clear = false; randomStrafe = false; if (side < 0) movePriority[0] += 9 else movePriority[1] += 9 }
            }

            if (T.i("move_flow") == 1 && !backingOff) {
                val now = System.currentTimeMillis()
                val oF = opponent()!!
                val oItem = oF.heldItem?.unlocalizedName?.lowercase() ?: ""
                if (now >= moveModeUntil) {
                    // head on: they're on the sword and we're ahead (hp / rods) or it's a sword fight up close;
                    // they're rodding / bowing at us: mostly strafe / zig-zag; otherwise a mix
                    val ahead = mc.thePlayer.health >= oF.health + 2 || plan.stance == "press"
                    var wS = T.p("mv_strafe"); var wH = T.p("mv_head"); var wZ = T.p("mv_zig")
                    if (oItem.contains("fishing") || oItem.contains("bow")) { wS *= 1.5; wZ *= 1.5; wH *= 0.4 }
                    else if (oItem.contains("sword") && (ahead || distance < 4.5)) wH *= 2.0
                    val r = Math.random() * (wS + wH + wZ)
                    val m = if (r < wS) 0 else if (r < wS + wH) 1 else 2
                    if (m != moveMode) best.spaghetcodes.duckdueller.learn.Extras.note("move: " + moveModeNames[m])
                    moveMode = m
                    moveModeUntil = now + RandomUtils.randomIntInRange(800, 2000)
                }
                // walking at a drawn bow: zig-zag so the arrow misses (a straight walk-in took a full-charge arrow)
                // committing in: straight and fast, no strafing on the way
                if (T.i("zone_all") == 1 && best.spaghetcodes.duckdueller.learn.Plan.phase == best.spaghetcodes.duckdueller.learn.Plan.Phase.ENTRY) moveMode = 1
                if (T.i("bow_zig") == 1 && oItem.contains("bow") && BowBrain.drawingAtUs(oF) && distance in 3f..25f) moveMode = 2
                when (moveMode) {
                    1 -> { movePriority[0] = 0; movePriority[1] = 0; randomStrafe = false; clear = true }
                    2 -> {
                        if (--zigTicks <= 0) { zigSide = -zigSide; zigTicks = RandomUtils.randomIntInRange(3, 7) }
                        movePriority[0] = 0; movePriority[1] = 0; randomStrafe = false; clear = false
                        if (zigSide < 0) movePriority[0] += 6 else movePriority[1] += 6
                    }
                }
            }

            // arrows: dodge one that's going to hit, zig-zag while they draw, juke when they let go (BowBrain)
            if (distance > 4) {
                val cur = if (Movement.left()) -1 else if (Movement.right()) 1 else 0
                when (BowBrain.dodge(mc.thePlayer, opponent()!!, cur)) {
                    -1 -> { clear = false; randomStrafe = false; movePriority[0] += 10 }
                    1 -> { clear = false; randomStrafe = false; movePriority[1] += 10 }
                }
                // drawing our own bow slows us to a crawl: an arrow on its way in -> drop the draw and get out of the way
                if (BowBrain.arrowIncoming && Mouse.isUsingProjectile() &&
                    mc.thePlayer.heldItem?.unlocalizedName?.lowercase()?.contains("bow") == true) {
                    cancelBow()
                }
            }

            // edges: never get pushed toward a drop behind us; angle our knockback toward one behind them (Plan)
            when (plan.edgeSide()) {
                -1 -> { clear = false; randomStrafe = false; movePriority[0] += plan.edgePriority() }
                1 -> { clear = false; randomStrafe = false; movePriority[1] += plan.edgePriority() }
            }

            // aiming a rod: strafe the way they're strafing, so they barely move across our view while the hook flies
            if (Mouse.rodAiming && mc.thePlayer.onGround) {
                val o = opponent()!!
                val yaw = Math.toRadians(mc.thePlayer.rotationYaw.toDouble())
                val side = (o.posX - o.lastTickPosX) * -Math.cos(yaw) + (o.posZ - o.lastTickPosZ) * -Math.sin(yaw)   // + = to our right (D)
                if (Math.abs(side) > 0.05) {
                    clear = false; randomStrafe = false
                    if (side > 0) movePriority[1] += 11 else movePriority[0] += 11
                }
            }

            // just got hit up close: switch strafe direction so their next swing has to re-aim across our delayed spot
            if (hitFlipTicks > 0) {
                hitFlipTicks--
                clear = false; randomStrafe = false
                if (hitFlipSide < 0) movePriority[0] += 11 else movePriority[1] += 11
            }
            // combo break: strong strafe, switching side every few ticks (their aim has to chase us across our own
            // delayed position), and no walking into the next hit unless they're in our range to hit back
            if (comboBreakTicks > 0) {
                comboBreakTicks--
                val T = best.spaghetcodes.duckdueller.learn.Tune
                if (comboBreakTicks % maxOf(T.i("cbreak_switch"), 2) == 0) comboBreakSide = -comboBreakSide
                clear = false; randomStrafe = false
                if (comboBreakSide < 0) movePriority[0] += 13 else movePriority[1] += 13
                if (distance > T.p("cbreak_hitback")) best.spaghetcodes.duckdueller.learn.Plan.hold(2)
            }

            // their rod flying at us: step out of its line (Extras, tuned)
            when (best.spaghetcodes.duckdueller.learn.Extras.dodge()) {
                -1 -> { clear = false; randomStrafe = false; movePriority[0] += 12 }
                1 -> { clear = false; randomStrafe = false; movePriority[1] += 12 }
            }

            handle(clear, randomStrafe, movePriority)
        }
    }

}