package best.spaghetcodes.duckdueller.bot.bots

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.BotBase
import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.bedwars.BwActions
import best.spaghetcodes.duckdueller.bot.bedwars.BwWorld
import best.spaghetcodes.duckdueller.bot.bedwars.Navigator
import best.spaghetcodes.duckdueller.bot.bedwars.Shop
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.ChatUtils
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.util.BlockPos
import net.minecraft.util.Vec3

/**
 * Bed Wars: collect iron, buy wool / a sword / a pickaxe, bridge to the nearest enemy bed, break it,
 * then hunt the remaining players. Fights anyone who comes close. After dying it collects a little
 * iron, buys wool and carries on; once eliminated it queues the next game.
 */
class Bedwars : BotBase("/play bedwars_eight_one") {

    override fun getName(): String = "Bed Wars"

    override val queueCommand: String
        get() = when (DuckDueller.config?.bedwarsMode ?: 0) {
            1 -> "/play bedwars_eight_two"
            2 -> "/play bedwars_four_three"
            3 -> "/play bedwars_four_four"
            else -> "/play bedwars_eight_one"
        }

    private enum class Step { IDLE, SCAN, COLLECT, TO_SHOP, SHOPPING, TO_BED, BREAK_BED, HUNT, HOME, DEAD }

    private var step = Step.IDLE
    private var inGame = false
    private var lastTick = -1

    private var spawn: BlockPos? = null
    private var scan: BwWorld.BedScan? = null
    private var ownBed: BlockPos? = null
    private val enemyBeds = ArrayList<BlockPos>()
    private var targetBed: BlockPos? = null
    private var generator: BlockPos? = null

    private var collectUntilIron = 28
    private var collectStartedAt = 0L
    private var deadSince = 0L
    private var stuckCount = 0
    private var fighting = false

    // ------------------------------------------------------------------ game start / end

    override fun isGameStartMessage(text: String): Boolean = text.contains("Protect your bed and destroy the enemy beds")

    override fun isGameEndMessage(text: String): Boolean = text.contains("1st Killer")

    override fun canAutoQueue(): Boolean = !inGame

    override fun onGameStart() {
        val p = mc.thePlayer ?: return
        inGame = true
        spawn = BwWorld.feet()
        scan = BwWorld.BedScan(spawn!!, 120, 14)
        ownBed = null
        enemyBeds.clear()
        targetBed = null
        generator = null
        fighting = false
        stuckCount = 0
        collectUntilIron = DuckDueller.config?.bedwarsIron ?: 28
        go(Step.SCAN)
        ChatUtils.info("Bed Wars: looking for the beds...")
        DebugLog.event("bedwars: game start at ${spawn}, health ${p.health}")
    }

    override fun onGameEnd() {
        inGame = false
        go(Step.IDLE)
        stopFight()
        Navigator.stop()
        Shop.abort()
        Movement.clearAll()
    }

    /** The nearest enemy that's alive and visible (not a teammate, not a spectator). */
    override fun findOpponent(): EntityPlayer? {
        val me = mc.thePlayer ?: return null
        var best: EntityPlayer? = null
        var bestD = 80.0 * 80.0
        for (e in mc.theWorld.playerEntities) {
            if (e === me || e.isInvisible || e.isDead || e.health <= 0f || e.isSpectator) continue
            if (me.isOnSameTeam(e)) continue
            val d = me.getDistanceSqToEntity(e)
            if (d < bestD) {
                bestD = d
                best = e
            }
        }
        return best
    }

    // ------------------------------------------------------------------ every tick

    override fun onTick() {
        val p = mc.thePlayer ?: return
        if (!inGame || mc.theWorld == null) return
        if (p.ticksExisted == lastTick) return // runs twice per tick otherwise
        lastTick = p.ticksExisted
        // a respawn can reset the duels state tracking: we're still in this game
        if (StateManager.state != StateManager.States.PLAYING) StateManager.state = StateManager.States.PLAYING
        forceOpponent(findOpponent())

        // dead: Bed Wars makes you a flying spectator until you respawn
        val dead = p.capabilities.allowFlying || p.isSpectator
        if (dead) {
            if (step != Step.DEAD) {
                go(Step.DEAD)
                deadSince = System.currentTimeMillis()
                stopFight()
                Navigator.stop()
                Shop.abort()
                Movement.clearAll()
                DebugLog.event("bedwars: died")
            } else if (System.currentTimeMillis() - deadSince > 15000) {
                ChatUtils.info("Bed Wars: eliminated, queueing the next game")
                inGame = false
                endGameNow()
            }
            return
        }
        if (step == Step.DEAD) {
            DebugLog.event("bedwars: respawned")
            collectUntilIron = DuckDueller.config?.bedwarsRespawnIron ?: 12
            go(Step.COLLECT)
        }

        // fighting comes first when someone is close
        val enemy = opponent()
        val enemyDist = if (enemy != null) p.getDistanceToEntity(enemy) else 999f
        if (DuckDueller.config?.bedwarsFight != false && enemy != null && enemyDist < 6f && step != Step.SHOPPING) {
            if (!fighting) {
                fighting = true
                Navigator.stop()
                DebugLog.event("bedwars: fighting ${enemy.name} at ${"%.1f".format(enemyDist)}")
            }
            fight(enemyDist)
            return
        }
        if (fighting && (enemy == null || enemyDist > 9f)) stopFight()
        if (fighting) {
            fight(enemyDist)
            return
        }

        when (step) {
            Step.SCAN -> {
                scan?.step()
                if (scan?.done == true) {
                    sortBeds()
                    go(Step.COLLECT)
                }
            }
            Step.COLLECT -> collect()
            Step.TO_SHOP -> toShop()
            Step.SHOPPING -> if (Shop.tick()) afterShopping()
            Step.TO_BED -> toBed()
            Step.BREAK_BED -> breakBed()
            Step.HUNT -> hunt()
            Step.HOME -> home()
            else -> {}
        }
    }

    // ------------------------------------------------------------------ steps

    private fun sortBeds() {
        val s = spawn ?: return
        val beds = BwWorld.distinctBeds(scan?.beds ?: emptyList()).sortedBy { it.distanceSq(s) }
        ownBed = beds.firstOrNull()
        enemyBeds.clear()
        enemyBeds.addAll(beds.drop(1))
        ChatUtils.info("Bed Wars: found ${beds.size} beds (${enemyBeds.size} enemy)")
        DebugLog.event("bedwars: own bed $ownBed, enemy beds $enemyBeds")
    }

    private fun collect() {
        val s = spawn ?: return
        if (collectStartedAt == 0L) collectStartedAt = System.currentTimeMillis()
        val iron = BwWorld.count("ingotIron")
        val waited = System.currentTimeMillis() - collectStartedAt
        if (iron >= collectUntilIron || waited > 40000) {
            collectStartedAt = 0L
            Navigator.stop()
            go(Step.TO_SHOP)
            return
        }
        // stand where the iron drops (the generator)
        if (generator == null) {
            val item = BwWorld.nearestItem("ingotIron", Vec3(s.x + 0.5, s.y.toDouble(), s.z + 0.5), 25.0)
            if (item != null) generator = BlockPos(item.posX, item.posY, item.posZ)
        }
        val g = generator ?: return
        Navigator.goTo(g, 0.6, false)
        Navigator.tick()
    }

    private fun toShop() {
        val s = spawn ?: return
        val villager = BwWorld.nearestShop(Vec3(s.x + 0.5, s.y.toDouble(), s.z + 0.5), 35.0)
        if (villager == null) {
            DebugLog.event("bedwars: no shopkeeper found, going without shopping")
            go(nextTarget())
            return
        }
        val v = BlockPos(villager.posX, villager.posY, villager.posZ)
        if (mc.thePlayer.getDistanceToEntity(villager) <= 2.8f) {
            Navigator.stop()
            Shop.start(shoppingList(), villager)
            go(Step.SHOPPING)
            return
        }
        Navigator.goTo(v, 2.2, false)
        if (Navigator.tick() == Navigator.Status.STUCK) {
            // can't walk there (e.g. it's past a gap): just shop from as close as we got, or go without
            if (mc.thePlayer.getDistanceToEntity(villager) <= 4.0f) {
                Shop.start(shoppingList(), villager)
                go(Step.SHOPPING)
            } else go(nextTarget())
        }
    }

    private fun shoppingList(): List<Shop.Want> = listOf(
        Shop.Want("Wool", "Blocks", 4) { BwWorld.blockCount() >= 48 },
        Shop.Want("Stone Sword", "Melee", 10) { BwWorld.has("swordStone") || BwWorld.has("swordIron") || BwWorld.has("swordDiamond") },
        Shop.Want("Wooden Pickaxe", "Tools", 10) { BwWorld.has("pickaxe") },
        Shop.Want("Wool", "Blocks", 4) { BwWorld.blockCount() >= 96 }
    )

    private fun afterShopping() {
        DebugLog.event("bedwars: shopping done (${BwWorld.blockCount()} blocks)")
        go(nextTarget())
    }

    /** Next enemy bed that's still standing, or hunt players. */
    private fun nextTarget(): Step {
        val s = spawn
        enemyBeds.removeAll { !BwWorld.isBed(it) && mc.theWorld.isBlockLoaded(it) }
        targetBed = if (s != null) enemyBeds.minByOrNull { Navigator.distTo(it) } else enemyBeds.firstOrNull()
        return if (targetBed != null) Step.TO_BED else Step.HUNT
    }

    private fun toBed() {
        val bed = targetBed ?: run { go(nextTarget()); return }
        if (mc.theWorld.isBlockLoaded(bed) && !BwWorld.isBed(bed)) {
            ChatUtils.info("Bed Wars: that bed is gone already")
            go(nextTarget())
            return
        }
        Navigator.goTo(bed, 2.5, true)
        when (Navigator.tick()) {
            Navigator.Status.ARRIVED -> go(Step.BREAK_BED)
            Navigator.Status.NO_BLOCKS -> {
                ChatUtils.info("Bed Wars: out of blocks, going home for more")
                go(Step.HOME)
            }
            Navigator.Status.STUCK -> {
                if (++stuckCount % 2 == 1) Movement.singleJump(150)
            }
            else -> {}
        }
    }

    private fun breakBed() {
        val bed = targetBed ?: run { go(nextTarget()); return }
        if (!BwWorld.isBed(bed)) {
            ChatUtils.info("Bed Wars: bed broken!")
            DebugLog.event("bedwars: broke the bed at $bed")
            Movement.clearAll()
            go(nextTarget())
            return
        }
        if (Navigator.distTo(bed) > 4.0) {
            go(Step.TO_BED)
            return
        }
        // dig through whatever covers it (wool, wood, end stone...), then the bed itself
        val obstacle = BwActions.firstObstacle(bed)
        BwActions.mine(if (obstacle != null && !BwWorld.isBed(obstacle)) obstacle else (obstacle ?: bed))
    }

    private fun hunt() {
        val enemy = opponent()
        if (enemy == null) {
            Navigator.stop()
            return // nobody around: wait (the fight check picks them up)
        }
        Navigator.goTo(BlockPos(enemy.posX, enemy.posY, enemy.posZ), 3.0, true)
        if (Navigator.tick() == Navigator.Status.NO_BLOCKS) go(Step.HOME)
    }

    /** Back to our generator (over our own bridge) to collect and buy more. */
    private fun home() {
        val g = generator ?: spawn ?: return
        Navigator.goTo(g, 1.0, BwWorld.blockCount() > 0)
        if (Navigator.tick() == Navigator.Status.ARRIVED) {
            collectUntilIron = DuckDueller.config?.bedwarsRespawnIron ?: 12
            go(Step.COLLECT)
        }
    }

    // ------------------------------------------------------------------ fighting

    private fun fight(dist: Float) {
        if (!BwWorld.hold("sword")) BwWorld.hold("pickaxe")
        Mouse.startTracking()
        Mouse.startLeftAC()
        // careful near edges: sneak there so knockback / walking doesn't drop us into the void
        val f = BwWorld.feet()
        val edge = listOf(f.north(), f.south(), f.east(), f.west()).any { !BwWorld.solid(it.down()) }
        if (edge) {
            Movement.stopSprinting()
            Movement.startSneaking()
        } else {
            Movement.stopSneaking()
            Movement.startSprinting()
        }
        if (dist > 2.4f) Movement.startForward() else Movement.stopForward()
    }

    private fun stopFight() {
        if (!fighting) return
        fighting = false
        Mouse.stopLeftAC()
        Mouse.stopTracking()
        Movement.clearAll()
        DebugLog.event("bedwars: fight over")
    }

    private fun go(s: Step) {
        if (s != step) DebugLog.event("bedwars: $step -> $s")
        step = s
        if (s == Step.TO_BED) stuckCount = 0
    }
}
