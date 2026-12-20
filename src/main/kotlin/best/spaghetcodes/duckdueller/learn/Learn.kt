package best.spaghetcodes.duckdueller.learn

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.utils.ChatUtils
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.client.entity.EntityOtherPlayerMP
import net.minecraft.entity.EntityLivingBase
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.util.MathHelper
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent
import net.minecraftforge.fml.common.gameevent.TickEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Random
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The self-improving part.
 *
 *  1. RECORDING: every match, every tick, the opponent (a real human) and the bot itself are written to
 *     config/losermod-learn/recordings/match-<time>.csv, plus who won. The opponent is what we learn from.
 *  2. MODEL: config/losermod-learn/active.json names the model to use (written by the trainer); the model file is a
 *     small neural network (JSON) that, from the fight situation, gives the next camera turn a human would make.
 *     While a model is loaded (and "Learned Aim" is on), it aims in melee range instead of the hand-written aim.
 *  3. RESULTS: one line per match in results.csv (which model, won or lost, hits landed / taken): the trainer keeps
 *     a new model only if it does at least as well as the one before, otherwise it switches back.
 *
 * The trainer (trainer.py, a Python program next to Minecraft) does the learning; this file never trains anything.
 * The features here and in trainer.py must stay exactly the same: each model file carries test cases that are
 * checked on load, and a model that doesn't match is refused.
 */
object Learn {
    private val mc get() = DuckDueller.mc
    val dir: File get() = File(mc.mcDataDir, "config/losermod-learn")
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "losermod-learn").apply { isDaemon = true } }

    /** One tick of one player: what the features are built from. */
    class Snap(val x: Double, val y: Double, val z: Double, val yaw: Float, val pitch: Float,
               val ground: Boolean, val hurt: Int, val swing: Boolean, val sprint: Boolean, val sneak: Boolean, val block: Boolean,
               // what they hold and do with it (recorded for learning rods, bows, switches, eating, timing)
               val item: Int = 0, val use: Int = 0, val hp: Float = 0f,
               val hook: Int = 0, val hookX: Double = 0.0, val hookY: Double = 0.0, val hookZ: Double = 0.0,
               val arrow: Int = 0, val thrown: Int = 0,
               // drops next to us (only for the bot itself): 1 front, 2 back, 4 left, 8 right
               val edges: Int = 0)

    /** Item kinds: 0 nothing, 1 sword, 2 rod, 3 bow, 4 golden apple, 5 potion, 6 other food, 7 block, 8 axe,
     *  9 pickaxe, 10 ender pearl, 11 other. */
    private fun itemKind(st: net.minecraft.item.ItemStack?): Int {
        val it = st?.item ?: return 0
        return when (it) {
            is net.minecraft.item.ItemSword -> 1
            is net.minecraft.item.ItemFishingRod -> 2
            is net.minecraft.item.ItemBow -> 3
            is net.minecraft.item.ItemAppleGold -> 4
            is net.minecraft.item.ItemPotion -> 5
            is net.minecraft.item.ItemFood -> 6
            is net.minecraft.item.ItemBlock -> 7
            is net.minecraft.item.ItemAxe -> 8
            is net.minecraft.item.ItemPickaxe -> 9
            is net.minecraft.item.ItemEnderPearl -> 10
            else -> 11
        }
    }

    /** This tick's rod hooks and newly appeared projectiles, per player. */
    private val hooks = HashMap<EntityPlayer, net.minecraft.entity.projectile.EntityFishHook>()
    private val seenProjectiles = HashSet<Int>()
    private val shotArrow = HashSet<EntityPlayer>()
    private val threw = HashMap<EntityPlayer, Int>() // 1 splash potion, 2 ender pearl, 3 snowball/egg

    private fun scanEntities(players: List<EntityPlayer>) {
        hooks.clear(); shotArrow.clear(); threw.clear()
        val w = mc.theWorld ?: return
        scan@ for (e in w.loadedEntityList) {
            when (e) {
                is net.minecraft.entity.projectile.EntityFishHook -> { val a = e.angler; if (a != null) hooks[a] = e }
                is net.minecraft.entity.projectile.EntityArrow, is net.minecraft.entity.projectile.EntityThrowable -> {
                    if (!seenProjectiles.add(e.entityId)) continue@scan
                    if (e.ticksExisted > 3) continue@scan // was already there (we just came into range)
                    // whose: the shooter if the game tells us, else whoever's eyes it came out of
                    val owner: EntityPlayer? = (if (e is net.minecraft.entity.projectile.EntityArrow) e.shootingEntity as? EntityPlayer
                        else (e as net.minecraft.entity.projectile.EntityThrowable).thrower as? EntityPlayer)
                        ?: players.minByOrNull { it.getDistanceSq(e.posX, e.posY - it.eyeHeight, e.posZ) }
                            ?.takeIf { it.getDistanceSq(e.posX, e.posY - it.eyeHeight, e.posZ) < 2.5 * 2.5 }
                    if (owner == null) continue@scan
                    when (e) {
                        is net.minecraft.entity.projectile.EntityArrow -> shotArrow.add(owner)
                        is net.minecraft.entity.projectile.EntityPotion -> threw[owner] = 1
                        is net.minecraft.entity.item.EntityEnderPearl -> threw[owner] = 2
                        else -> threw[owner] = 3
                    }
                }
            }
        }
        if (seenProjectiles.size > 5000) seenProjectiles.clear()
    }

    private fun snapOf(e: EntityPlayer, other: EntityPlayer, swing: Boolean): Snap {
        val h = hooks[e]
        val hookState = when {
            h == null -> 0
            h.caughtEntity === other -> 3
            h.caughtEntity != null -> 2
            else -> 1
        }
        return Snap(px(e), py(e), pz(e), if (e === mc.thePlayer) e.rotationYaw else e.rotationYawHead, e.rotationPitch,
            e.onGround, e.hurtTime, swing, e.isSprinting, e.isSneaking, e.isBlocking,
            itemKind(e.heldItem), if (e.isUsingItem) e.itemInUseDuration.coerceAtLeast(1) else 0, e.health,
            hookState, h?.posX ?: 0.0, h?.posY ?: 0.0, h?.posZ ?: 0.0,
            if (e in shotArrow) 1 else 0, threw[e] ?: 0,
            if (e === mc.thePlayer) Tactics.edges(e) else 0)
    }

    // ------------------------------------------------------------------ capture (once per tick)
    private var capturedTick = -1
    private var pendingRow: Triple<Int, Snap, Snap>? = null
    private val selfHist = ArrayList<Snap>() // newest first, up to 48
    private val oppHist = ArrayList<Snap>()
    private var histOpp: EntityPlayer? = null
    private var selfLastSwing = -100
    private var oppLastSwing = -100
    private var selfSwingProg = 0; private var selfSwingIn = false
    private var oppSwingProg = 0; private var oppSwingIn = false
    private var selfHurtLast = 0; private var oppHurtLast = 0

    private fun swingStarted(e: EntityLivingBase, lastProg: Int, lastIn: Boolean): Boolean =
        e.isSwingInProgress && (!lastIn || e.swingProgressInt < lastProg)

    /** Exact server position for other players (the client smooths their movement over 3 ticks). */
    private fun px(e: EntityPlayer) = if (e is EntityOtherPlayerMP) e.serverPosX / 32.0 else e.posX
    private fun py(e: EntityPlayer) = if (e is EntityOtherPlayerMP) e.serverPosY / 32.0 else e.posY
    private fun pz(e: EntityPlayer) = if (e is EntityOtherPlayerMP) e.serverPosZ / 32.0 else e.posZ

    private fun opponent(): EntityPlayer? = DuckDueller.bot?.opponent()

    /** Takes this tick's snapshot of us and the opponent (safe to call more than once a tick). */
    fun capture() {
        val p = mc.thePlayer ?: return
        if (p.ticksExisted == capturedTick) return
        capturedTick = p.ticksExisted
        val o = opponent()
        if (o == null || o.isDead) { selfHist.clear(); oppHist.clear(); histOpp = null; return }
        if (o !== histOpp) { selfHist.clear(); oppHist.clear(); histOpp = o }
        val tick = p.ticksExisted
        val sSw = swingStarted(p, selfSwingProg, selfSwingIn)
        selfSwingProg = p.swingProgressInt; selfSwingIn = p.isSwingInProgress
        val oSw = swingStarted(o, oppSwingProg, oppSwingIn)
        oppSwingProg = o.swingProgressInt; oppSwingIn = o.isSwingInProgress
        if (sSw) selfLastSwing = tick
        if (oSw) oppLastSwing = tick
        scanEntities(listOf(p, o))
        val s = snapOf(p, o, sSw)
        val t = snapOf(o, p, oSw)
        selfHist.add(0, s); if (selfHist.size > 48) selfHist.removeAt(48)
        oppHist.add(0, t); if (oppHist.size > 48) oppHist.removeAt(48)
        // hits (for the results): a fresh hurt animation, while close
        val dist = sqrt((s.x - t.x) * (s.x - t.x) + (s.z - t.z) * (s.z - t.z))
        if (dist < 6.0) {
            if (o.hurtTime > oppHurtLast) hitsLanded++
            if (p.hurtTime > selfHurtLast) hitsTaken++
        }
        oppHurtLast = o.hurtTime; selfHurtLast = p.hurtTime
        OppMemory.update(tick, s, t, ping())
        pendingRow = Triple(tick, s, t) // written after this tick's decisions (onTick)
    }

    // ------------------------------------------------------------------ features (keep identical to trainer.py)
    const val N_FEATURES = 37
    const val HIST = 41
    private val MODES = listOf("Classic", "OP", "Combo", "Boxing", "Sumo")

    private fun wrap(a: Double): Double { var v = a % 360.0; if (v >= 180.0) v -= 360.0; if (v < -180.0) v += 360.0; return v }

    private fun modeIndex(): Int = MODES.indexOf(DuckDueller.bot?.javaClass?.simpleName ?: "")

    /**
     * The fight as the subject sees it. s[0] = subject now, s[1] = a tick ago ... (a shorter history repeats its
     * oldest tick); t likewise for the one they're fighting. mode = duel mode index (-1 unknown).
     */
    fun features(sl: List<Snap>, tl: List<Snap>, mode: Int): DoubleArray {
        fun s(k: Int) = sl[minOf(k, sl.size - 1)]
        fun t(k: Int) = tl[minOf(k, tl.size - 1)]
        val f = DoubleArray(N_FEATURES)
        val ex = s(0).x; val ey = s(0).y + 1.62; val ez = s(0).z
        val dx = t(0).x - ex; val dz = t(0).z - ez; val dy = t(0).y + 1.2 - ey
        val h = sqrt(dx * dx + dz * dz).coerceAtLeast(1e-6)
        val yawTo = Math.toDegrees(atan2(dz, dx)) - 90.0
        val pitchTo = -Math.toDegrees(atan2(dy, h))
        f[0] = wrap(yawTo - s(0).yaw) / 30.0
        f[1] = (pitchTo - s(0).pitch) / 30.0
        f[2] = h / 6.0
        f[3] = (t(0).y - s(0).y) / 2.0
        val yr = Math.toRadians(s(0).yaw.toDouble())
        val fx = -sin(yr); val fz = cos(yr)
        val svx = s(0).x - s(1).x; val svz = s(0).z - s(1).z
        f[4] = (svx * fx + svz * fz) * 5.0
        f[5] = (svx * fz - svz * fx) * 5.0
        val rx = dx / h; val rz = dz / h
        val tvx = t(0).x - t(1).x; val tvz = t(0).z - t(1).z
        f[6] = (tvx * rx + tvz * rz) * 5.0
        f[7] = (-tvx * rz + tvz * rx) * 5.0
        f[8] = (-svx * rz + svz * rx) * 5.0
        f[9] = wrap((s(0).yaw - s(2).yaw).toDouble()) / 2.0 / 10.0
        f[10] = (s(0).pitch - s(2).pitch) / 2.0 / 10.0
        f[11] = wrap((s(2).yaw - s(4).yaw).toDouble()) / 2.0 / 10.0
        f[12] = (s(2).pitch - s(4).pitch) / 2.0 / 10.0
        f[13] = if (s(0).ground) 1.0 else 0.0
        f[14] = if (t(0).ground) 1.0 else 0.0
        f[15] = s(0).hurt / 10.0
        f[16] = t(0).hurt / 10.0
        var since = 20
        for (k in 0..20) if (s(k).swing) { since = k; break }
        f[17] = since / 20.0
        f[18] = s(0).hp / 20.0
        f[19] = t(0).hp / 20.0
        f[20] = if (s(0).item == 1) 1.0 else 0.0
        f[21] = if (s(0).item == 2) 1.0 else 0.0
        f[22] = if (t(0).item == 2 || t(0).item == 3) 1.0 else 0.0
        f[23] = if (t(0).hook == 3) 1.0 else 0.0
        f[24] = if (s(0).hook > 0) 1.0 else 0.0
        // the last 2 seconds
        val tang = DoubleArray(40) { k -> -(t(k).x - t(k + 1).x) * rz + (t(k).z - t(k + 1).z) * rx }
        var m = 0.0; for (k in 0 until 20) m += tang[k]; f[25] = m / 20.0 * 5.0
        fun sg(v: Double) = if (v > 0.03) 1 else if (v < -0.03) -1 else 0
        var sw = 0; for (k in 0 until 39) if (sg(tang[k]) * sg(tang[k + 1]) == -1) sw++; f[26] = sw / 5.0
        var hl = 0; var ht = 0
        for (k in 0 until 40) { if (t(k).hurt > t(k + 1).hurt) hl++; if (s(k).hurt > s(k + 1).hurt) ht++ }
        f[27] = hl / 5.0; f[28] = ht / 5.0
        var turn = 0.0; for (k in 0 until 20) turn += Math.abs(wrap((s(k).yaw - s(k + 1).yaw).toDouble())); f[29] = turn / 20.0 / 10.0
        val d20 = sqrt((t(20).x - s(20).x) * (t(20).x - s(20).x) + (t(20).z - s(20).z) * (t(20).z - s(20).z))
        f[30] = (h - d20) / 4.0
        var cast = 40
        for (k in 0 until 40) if (s(k).hook > 0 && s(k + 1).hook == 0) { cast = k; break }
        f[31] = cast / 40.0
        for (i in 0 until 5) f[32 + i] = if (mode == i) 1.0 else 0.0
        return f
    }

    // ------------------------------------------------------------------ the learned parts (aim, move, rod)
    private class Net(val mean: DoubleArray, val std: DoubleArray, val layers: List<Pair<Array<DoubleArray>, DoubleArray>>, val cols: IntArray?) {
        fun run(f: DoubleArray): DoubleArray {
            val x0 = if (cols != null) DoubleArray(cols.size) { f[cols[it]] } else f
            var x = DoubleArray(x0.size) { (x0[it] - mean[it]) / std[it] }
            for ((li, l) in layers.withIndex()) {
                val (w, b) = l
                val y = DoubleArray(b.size) { o -> var a = b[o]; val row = w[o]; for (i in x.indices) a += row[i] * x[i]; a }
                if (li < layers.size - 1) for (i in y.indices) if (y[i] < 0) y[i] = 0.0 // ReLU
                x = y
            }
            return x
        }
    }

    private class Part(val name: String, val nets: Map<String, Net>, val rateScale: Double, val params: Map<String, Double>? = null,
                       val useHeads: IntArray? = null, val margin: Double = 0.0)

    private val parts = HashMap<String, Part?>() // loaded files by name (null = failed)
    private var keptNames = mapOf("aim" to "none", "move" to "none", "rod" to "none", "tac" to "none", "tune" to "none")
    private var testNames: Map<String, String>? = null
    private var useNames = keptNames
    private var aim: Part? = null
    private var move: Part? = null
    private var rod: Part? = null
    private var tac: Part? = null
    private var tune: Part? = null
    private var priorName = "none"
    private var tacName = "none"
    private var exploreShare = 0.0
    private var activeMtime = -1L
    private var activeCheckAt = 0L
    private val rng = Random()

    /** "a:aim-v3|m:none|r:none": which parts this match really uses (a part that failed to load counts as none). */
    fun tag() = "a:${aim?.name ?: "none"}|m:${move?.name ?: "none"}|r:${rod?.name ?: "none"}|t:${tacName}|u:${tune?.name ?: "none"}"

    private fun arr(j: com.google.gson.JsonArray) = DoubleArray(j.size()) { j[it].asDouble }

    private fun names(o: JsonObject?): Map<String, String>? {
        if (o == null) return null
        fun n(k: String) = o.get(k)?.takeIf { it.isJsonPrimitive }?.asString ?: "none"
        return mapOf("aim" to n("aim"), "move" to n("move"), "rod" to n("rod"), "tac" to n("tac"), "tune" to n("tune"))
    }

    /** Re-reads active.json when it changed (checked every few seconds). */
    fun refreshModel() {
        val now = System.currentTimeMillis()
        if (now < activeCheckAt) return
        activeCheckAt = now + 5000
        val f = File(dir, "active.json")
        if (!f.exists() || f.lastModified() == activeMtime) return
        activeMtime = f.lastModified()
        try {
            val j = JsonParser().parse(f.readText()).asJsonObject
            keptNames = names(j) ?: keptNames
            testNames = j.get("test")?.takeIf { it.isJsonObject }?.asJsonObject?.let { names(it) }
            priorName = j.get("prior")?.takeIf { it.isJsonPrimitive }?.asString ?: "none"
            controlShare = j.get("control")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
            exploreShare = j.get("explore")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
            // the click rhythm the trainer fitted to human swings (irregularity, pauses)
            j.get("click")?.takeIf { it.isJsonObject }?.asJsonObject?.let { c ->
                c.get("spread")?.asDouble?.let { best.spaghetcodes.duckdueller.bot.player.Mouse.clickSpread = it.coerceIn(0.04, 0.4) }
                c.get("pause_p")?.asDouble?.let { best.spaghetcodes.duckdueller.bot.player.Mouse.clickPause = it.coerceIn(0.0, 0.2) }
            }
            if (recFile == null) chooseSet(false) // between matches: switch now; during a match: at the next one
        } catch (e: Exception) {
            ChatUtils.info("Learning: couldn't read active.json (${e.message})")
        }
    }

    private var controlShare = 0.0
    private val NONE = mapOf("aim" to "none", "move" to "none", "rod" to "none", "tac" to "none", "tune" to "none")

    /**
     * For each match: plain hand-written play (a fixed share, the yardstick everything is compared with), the kept
     * parts, or (while one is being tested) the setup being tested.
     */
    private fun chooseSet(newMatch: Boolean) {
        val t = testNames
        val r = rng.nextDouble()
        var explore = false
        useNames = when {
            !newMatch -> keptNames
            r < controlShare -> NONE
            // trying fight options out, to learn what works (judged separately: never counts for or against a model)
            r < controlShare + exploreShare -> { explore = true; keptNames }
            t != null && rng.nextDouble() < 0.6 -> t
            else -> keptNames
        }
        aim = load(useNames["aim"]!!, "aim")
        move = load(useNames["move"]!!, "move")
        rod = load(useNames["rod"]!!, "rod")
        // explore matches use the kept tactics too (trying things where its networks disagree)
        tac = load(useNames["tac"] ?: "none", "tac")
        tacName = if (explore) "explore" else (tac?.name ?: "none")
        val tn = tac?.nets?.entries?.filter { it.key.startsWith("n") }?.sortedBy { it.key }
            ?.map { e -> { x: DoubleArray -> e.value.run(x) } } ?: emptyList()
        Tactics.use(tn, explore, tac?.useHeads, tac?.margin ?: 0.0)
        // what players who beat the bot did: guides which options the tactics try
        val pn = load(priorName, "prior")?.nets?.get("prior")
        Tactics.usePrior(if (pn != null) { x: DoubleArray -> pn.run(x) } else null)
        tune = load(useNames["tune"] ?: "none", "tune")
        Tune.set(tune?.params)
    }

    private fun load(name: String, kind: String): Part? {
        if (name == "none") return null
        if (parts.containsKey(name)) return parts[name]
        val p = try {
            val j = JsonParser().parse(File(dir, "models/$name.json").readText()).asJsonObject
            if (j.get("kind")?.asString == "tune") {
                val pm = LinkedHashMap<String, Double>()
                for ((k, v) in j.getAsJsonObject("params").entrySet()) pm[k] = v.asDouble
                parts[name] = Part(name, emptyMap(), 1.0, pm)
                return parts[name]
            }
            val nets = HashMap<String, Net>()
            for ((k, nj) in j.getAsJsonObject("nets").entrySet()) {
                val o = nj.asJsonObject
                val layers = o.getAsJsonArray("layers").map { lj ->
                    val lo = lj.asJsonObject
                    Pair(lo.getAsJsonArray("w").map { arr(it.asJsonArray) }.toTypedArray(), arr(lo.getAsJsonArray("b")))
                }
                val cols = o.getAsJsonArray("cols")?.let { c -> IntArray(c.size()) { c[it].asInt } }
                nets[k] = Net(arr(o.getAsJsonArray("mean")), arr(o.getAsJsonArray("std")), layers, cols)
            }
            val uh = j.getAsJsonArray("use_heads")?.let { a -> IntArray(a.size()) { a[it].asInt } }
            val part = Part(name, nets, j.get("rate_scale")?.asDouble ?: 1.0, null, uh, j.get("margin")?.asDouble ?: 0.0)
            if (!selfTest(j, part)) {
                ChatUtils.info("Learning: $kind model $name failed its check (features don't match), not using it")
                null
            } else {
                ChatUtils.info("Learning: loaded $kind model $name")
                part
            }
        } catch (e: Exception) {
            ChatUtils.info("Learning: couldn't load $kind model $name (${e.message})")
            null
        }
        parts[name] = p
        return p
    }

    /** The trainer stores raw situations with the features and outputs it computed: ours must match. */
    private fun selfTest(j: JsonObject, part: Part): Boolean {
        val tests = j.getAsJsonArray("tests") ?: return false
        for (tj in tests) {
            val t = tj.asJsonObject
            fun snaps(a: com.google.gson.JsonArray) = a.map { s ->
                val v = arr(s.asJsonArray) // x y z yaw pitch ground hurt swing hp item hook (sprint use)
                Snap(v[0], v[1], v[2], v[3].toFloat(), v[4].toFloat(), v[5] > 0.5, v[6].toInt(), v[7] > 0.5,
                    v.size > 11 && v[11] > 0.5, false, false,
                    item = v[9].toInt(), hp = v[8].toFloat(), hook = v[10].toInt(), use = if (v.size > 12) v[12].toInt() else 0)
            }
            val tactics = j.get("kind")?.asString == "tac"
            val f = if (tactics) Tactics.features(snaps(t.getAsJsonArray("s")), snaps(t.getAsJsonArray("t")), t.get("mode").asInt, t.get("edges").asInt,
                    arr(t.getAsJsonArray("mem")))
                else features(snaps(t.getAsJsonArray("s")), snaps(t.getAsJsonArray("t")), t.get("mode").asInt)
            val fe = arr(t.getAsJsonArray("f"))
            for (i in f.indices) if (Math.abs(f[i] - fe[i]) > 1e-3) return false
            for ((k, oj) in t.getAsJsonObject("out").entrySet()) {
                val out = part.nets[k]?.run(fe) ?: return false
                val oe = arr(oj.asJsonArray)
                for (i in oe.indices) if (Math.abs(out[i] - oe[i]) > 1e-3) return false
            }
        }
        return true
    }

    private fun myFeatures(): DoubleArray? {
        capture()
        if (selfHist.size < 3 || oppHist.size < 3) return null
        return features(selfHist, oppHist, modeIndex())
    }

    // ---- aim
    private var aimedTick = -1
    private var noiseYaw = 0.0
    private var noisePitch = 0.0

    /**
     * The learned camera turn for this tick (yaw, pitch in degrees), or null to use the normal aim: no aim model,
     * too far for melee, or rod in hand.
     */
    fun aimStep(): FloatArray? {
        if (DuckDueller.config?.learnedAim == false) return null
        refreshModel()
        val n = aim?.nets?.get("main") ?: return null
        val p = mc.thePlayer ?: return null
        val f = myFeatures() ?: return null
        if (f[2] * 6.0 > 6.0 || Math.abs(f[0] * 30.0) > 100.0 || f[21] > 0.5) return null
        if (p.ticksExisted == aimedTick) return floatArrayOf(0f, 0f) // this tick's turn is done
        aimedTick = p.ticksExisted
        val o = n.run(f)
        val temp = (DuckDueller.config?.learnedAimRandomness ?: 100) / 100.0
        // human wobble drifts (a hand doesn't shake randomly every 50 ms): smoothed noise, not fresh each tick
        noiseYaw = 0.75 * noiseYaw + 0.66 * rng.nextGaussian()
        noisePitch = 0.75 * noisePitch + 0.66 * rng.nextGaussian()
        var dyaw = (o[0] + exp(o[2].coerceIn(-5.0, 2.0)) * noiseYaw * temp) * 10.0
        var dpitch = (o[1] + exp(o[3].coerceIn(-5.0, 2.0)) * noisePitch * temp) * 10.0
        // keep it on them: the model gives the human style of turning, but if that would leave the crosshair off
        // their hitbox, pull most of the way back on
        val h = f[2] * 6.0
        val yawErr = f[0] * 30.0 - dyaw
        val halfW = Math.toDegrees(atan2(0.4, h.coerceAtLeast(0.5)))
        if (Math.abs(yawErr) > halfW) dyaw += Math.signum(yawErr) * (Math.abs(yawErr) - halfW) * 0.7
        val eyeY = p.posY + 1.62
        val o0 = oppHist[0]
        val top = -Math.toDegrees(atan2(o0.y + 1.7 - eyeY, h.coerceAtLeast(0.5)))
        val bottom = -Math.toDegrees(atan2(o0.y + 0.3 - eyeY, h.coerceAtLeast(0.5)))
        val newPitch = p.rotationPitch + dpitch
        if (newPitch < top) dpitch += (top - newPitch) * 0.7
        else if (newPitch > bottom) dpitch += (bottom - newPitch) * 0.7
        return floatArrayOf(dyaw.coerceIn(-45.0, 45.0).toFloat(), dpitch.coerceIn(-30.0, 30.0).toFloat())
    }

    // ---- movement
    private var curFwd = 1
    private var curSide = 1
    private var heldSince = 0
    private var jumpTick = -1

    private fun softmax(o: DoubleArray, from: Int): DoubleArray {
        val m = maxOf(o[from], o[from + 1], o[from + 2])
        val e = DoubleArray(3) { exp(o[from + it] - m) }
        val s = e.sum()
        return DoubleArray(3) { e[it] / s }
    }

    private fun sigmoid(v: Double) = 1.0 / (1.0 + exp(-v))

    private fun pick(probs: DoubleArray, cur: Int): Int {
        // keys are held like a person holds them: change only when the model clearly prefers something else
        var best = 0; for (i in 1..2) if (probs[i] > probs[best]) best = i
        return if (best != cur && probs[best] > probs[cur] + 0.15) best else cur
    }

    /** Runs every tick: in a fight (within 8 blocks), the movement model holds the movement keys. */
    private fun moveTick() {
        val p = mc.thePlayer
        val n = move?.nets?.get("main")
        val ok = n != null && p != null && DuckDueller.config?.learnedMove != false &&
            StateManager.state == StateManager.States.PLAYING && DuckDueller.bot?.toggled() == true &&
            !best.spaghetcodes.duckdueller.bot.player.Mouse.isUsingProjectile() &&
            !best.spaghetcodes.duckdueller.bot.player.Mouse.isUsingPotion() &&
            !best.spaghetcodes.duckdueller.bot.player.Mouse.isRunningAway()
        if (Tactics.active() && p != null && StateManager.state == StateManager.States.PLAYING && DuckDueller.bot?.toggled() == true) {
            capture()
            val o = opponent()
            if (o != null && selfHist.size >= 2) {
                val d = sqrt((selfHist[0].x - oppHist[0].x).let { it * it } + (selfHist[0].z - oppHist[0].z).let { it * it })
                Tactics.tick(p, selfHist, oppHist, modeIndex(), selfHist[0].edges, OppMemory.vector(), d in 5.7..6.5 || d in 9.0..9.5)
            }
            return
        }
        val f = if (ok) myFeatures() else null
        if (f == null || f[2] * 6.0 > 8.0 || n == null || p == null || Plan.steering()) {
            if (best.spaghetcodes.duckdueller.bot.player.Movement.learnedControl) best.spaghetcodes.duckdueller.bot.player.Movement.learnedControl = false
            return
        }
        val o = n.run(f)
        heldSince++
        if (heldSince >= 3) {
            val nf = pick(softmax(o, 0), curFwd)
            val ns = pick(softmax(o, 3), curSide)
            if (nf != curFwd || ns != curSide) heldSince = 0
            curFwd = nf; curSide = ns
        }
        var fwd = curFwd == 2; var back = curFwd == 0
        var left = curSide == 2; var right = curSide == 0
        // never walk off an edge (the model has no idea where the void is)
        val wu = best.spaghetcodes.duckdueller.utils.WorldUtils
        if (fwd && wu.airInFront(p, 1.5f)) fwd = false
        if (back && wu.airInBack(p, 1.5f)) back = false
        if (left && wu.airOnLeft(p, 1.5f)) left = false
        if (right && wu.airOnRight(p, 1.5f)) right = false
        val pj = sigmoid(o[6])
        if (p.onGround && pj > 0.5 && rng.nextDouble() < pj && !wu.airInFront(p, 2.5f)) jumpTick = p.ticksExisted
        val jump = p.ticksExisted - jumpTick < 2
        val sprint = sigmoid(o[7]) > 0.5 && fwd
        best.spaghetcodes.duckdueller.bot.player.Movement.learnedControl = true
        best.spaghetcodes.duckdueller.bot.player.Movement.learnedKeys(fwd, back, left, right, jump, sprint)
    }

    // ---- items (classic tactics)
    /** The learned item choice this tick: 0 sword only, 1 rod, 2 bow; null = the bot's own rules. */
    fun itemNow(): Int? {
        val p = mc.thePlayer ?: return null
        return if (Tactics.active()) Tactics.itemNow(p.ticksExisted) else null
    }

    private fun ping(): Int = try {
        mc.netHandler?.getPlayerInfo(mc.thePlayer.uniqueID)?.responseTime ?: 0
    } catch (_: Exception) { 0 }

    /**
     * What we've seen of THIS opponent so far this match (keep identical to trainer.py opp_memory): rod casts per
     * minute, strafe switches per second, how often they jump-reset, how often they back off up close, their share of
     * the hits, how often they sprint up close, how far away they rod from, how long the fight has gone, our ping.
     */
    object OppMemory {
        private var rowsSeen = 0
        private var prevTick = -10
        private var prev: Pair<Snap, Snap>? = null
        private var C = 0; private var SW = 0; private var JR = 0; private var H = 0; private var B = 0
        private var AW = 0; private var CL = 0; private var SP = 0
        private var cdist = 0.0
        private var prevSg = 0
        private var lastHitRow = -100
        var ping = 0; private set

        fun reset() {
            rowsSeen = 0; prevTick = -10; prev = null
            C = 0; SW = 0; JR = 0; H = 0; B = 0; AW = 0; CL = 0; SP = 0
            cdist = 0.0; prevSg = 0; lastHitRow = -100
        }

        fun update(tick: Int, s: Snap, t: Snap, pingNow: Int) {
            val i = rowsSeen
            ping = pingNow
            val dx = t.x - s.x; val dz = t.z - s.z
            val d = sqrt(dx * dx + dz * dz).coerceAtLeast(1e-6)
            var sg = 0
            val pv = prev
            if (pv != null && tick - prevTick == 1) {
                val (ps, pt) = pv
                val rx = dx / d; val rz = dz / d
                val mx = t.x - pt.x; val mz = t.z - pt.z
                val tang = -mx * rz + mz * rx
                sg = if (tang > 0.03) 1 else if (tang < -0.03) -1 else 0
                if (sg * prevSg == -1) SW++
                if (t.hook > 0 && pt.hook == 0) { C++; cdist += d }
                if (t.hurt > pt.hurt) { H++; lastHitRow = i }
                if (s.hurt > ps.hurt) B++
                if (t.y - pt.y > 0.25 && pt.ground && i - lastHitRow <= 3) JR++
                if (d < 6) {
                    CL++
                    if (mx * rx + mz * rz > 0.05) AW++
                    if (t.sprint) SP++
                }
            }
            prevSg = sg
            prev = Pair(s, t)
            prevTick = tick
            rowsSeen++
        }

        fun vector(): DoubleArray {
            val sec = rowsSeen / 20.0
            return doubleArrayOf(C / maxOf(sec / 60.0, 0.25) / 3.0, SW / maxOf(sec, 5.0), (JR + 0.5) / (H + 2),
                (AW + 1.0) / (CL + 4), (B + 1.0) / (H + B + 2), (SP + 1.0) / (CL + 2), (cdist + 6) / (C + 1) / 6.0,
                minOf(sec, 120.0) / 60.0, ping / 200.0)
        }
    }

    // ---- rod
    /** Whether to cast the rod this tick (learned from when players cast), or null to use the bot's own rule. */
    private var rodTick = -1
    private var rodDecision = false

    fun rodNow(): Boolean? {
        refreshModel()
        if (DuckDueller.config?.learnedRod == false) return null
        val r = rod ?: return null
        val n = r.nets["cast"] ?: return null
        val p = mc.thePlayer ?: return null
        if (p.ticksExisted == rodTick) return rodDecision // the bot asks twice a tick: one decision per tick
        rodTick = p.ticksExisted
        rodDecision = false
        val f = myFeatures() ?: return null
        if (f[24] > 0.5) return false // already out
        // per tick chance; casts were learned on the two ticks before each one, hence the half
        val pr = sigmoid(n.run(f)[0]) * r.rateScale * 0.5
        rodDecision = rng.nextDouble() < pr.coerceIn(0.0, 0.5)
        return rodDecision
    }

    /** Where to aim the rod (yaw, pitch), learned from casts that hooked; null = the bot's own rod aim. */
    fun rodAim(): FloatArray? {
        if (DuckDueller.config?.learnedRod == false) return null
        val n = rod?.nets?.get("aim") ?: return null
        val p = mc.thePlayer ?: return null
        val f = myFeatures() ?: return null
        val o = n.run(f)
        val yaw = p.rotationYaw + f[0] * 30.0 + o[0] * 10.0
        val pitch = p.rotationPitch + f[1] * 30.0 + o[1] * 10.0
        return floatArrayOf(yaw.toFloat(), pitch.coerceIn(-90.0, 90.0).toFloat())
    }

    // ------------------------------------------------------------------ recording
    private val rows = StringBuilder()
    private var recFile: File? = null
    private var hitsLanded = 0
    private var hitsTaken = 0
    private var matchModel = "none"
    fun modelTag() = matchModel
    private var lastFlush = 0L

    private fun snapCsv(s: Snap) = "%.3f,%.3f,%.3f,%.2f,%.2f,%d,%d,%d,%d,%d,%d,%d,%d,%.1f,%d,%.2f,%.2f,%.2f,%d,%d".format(java.util.Locale.ROOT,
        s.x, s.y, s.z, s.yaw, s.pitch, if (s.ground) 1 else 0, s.hurt, if (s.swing) 1 else 0,
        if (s.sprint) 1 else 0, if (s.sneak) 1 else 0, if (s.block) 1 else 0,
        s.item, s.use, s.hp, s.hook, s.hookX, s.hookY, s.hookZ, s.arrow, s.thrown)

    private fun record(tick: Int, self: Snap, opp: Snap) {
        if (DuckDueller.config?.learnRecord == false) return
        if (StateManager.state != StateManager.States.PLAYING) return
        if (recFile == null) startRecording()
        rows.append(tick).append(',').append(snapCsv(self)).append(',').append(snapCsv(opp))
        val dec = Tactics.recorded
        for (i in 0 until 5) rows.append(',').append(dec[i])
        rows.append(',').append(Tactics.recordedExplore).append(',').append(self.edges).append(',').append(OppMemory.ping).append('\n')
        val now = System.currentTimeMillis()
        if (now - lastFlush > 5000) flush()
    }

    private fun startRecording() {
        val d = File(dir, "recordings"); d.mkdirs()
        val name = "match-" + SimpleDateFormat("yyyyMMdd-HHmmss").format(Date()) + ".csv.part"
        recFile = File(d, name)
        val cols = listOf("x", "y", "z", "yaw", "pitch", "ground", "hurt", "swing", "sprint", "sneak", "block",
            "item", "use", "hp", "hook", "hookx", "hooky", "hookz", "arrow", "thrown")
        rows.setLength(0)
        rows.append("# losermod-learn v4 model=").append(matchModel).append(" bot=").append(DuckDueller.bot?.javaClass?.simpleName ?: "?").append('\n')
        rows.append("tick,").append(cols.joinToString(",") { "b_$it" }).append(',').append(cols.joinToString(",") { "h_$it" }).append(",dmove,dhit,djump,dclick,drod,explore,edges,ping\n")
        lastFlush = System.currentTimeMillis()
    }

    private fun flush() {
        val f = recFile ?: return
        val text = rows.toString(); rows.setLength(0)
        lastFlush = System.currentTimeMillis()
        writer.execute { try { f.appendText(text) } catch (_: Exception) {} }
    }

    /** End of the match: who won. The file is renamed to .csv once complete (the trainer only reads those). */
    fun matchResult(botWon: Boolean?) {
        try { Plan.matchEnd(botWon, matchModel) } catch (_: Exception) {}
        val f = recFile ?: return
        recFile = null
        rows.append("#result,").append(when (botWon) { true -> "bot"; false -> "human"; null -> "unknown" }).append('\n')
        val text = rows.toString(); rows.setLength(0)
        val line = "%d,%s,%s,%d,%d\n".format(System.currentTimeMillis() / 1000, matchModel,
            when (botWon) { true -> "1"; false -> "0"; null -> "" }, hitsLanded, hitsTaken)
        writer.execute {
            try {
                f.appendText(text)
                f.renameTo(File(f.parentFile, f.name.removeSuffix(".part")))
                val r = File(dir, "results.csv")
                if (!r.exists()) r.writeText("time,model,won,landed,taken\n")
                r.appendText(line)
            } catch (_: Exception) {}
        }
    }

    private var wasPlaying = false

    @SubscribeEvent
    fun onTick(ev: TickEvent.ClientTickEvent) {
        if (ev.phase != TickEvent.Phase.START) return
        if (mc.thePlayer == null || mc.theWorld == null) {
            if (recFile != null) matchResult(null)
            best.spaghetcodes.duckdueller.bot.player.Movement.learnedControl = false
            wasPlaying = false
            return
        }
        val playing = StateManager.state == StateManager.States.PLAYING
        if (playing && !wasPlaying) {
            // a new match: kept parts, or (half the time, while one is tested) the setup being tested
            refreshModel()
            Tactics.stop()
            chooseSet(true)
            matchModel = tag()
            hitsLanded = 0; hitsTaken = 0
            OppMemory.reset()
            Extras.reset()
        }
        wasPlaying = playing
        if (playing) {
            capture()
            moveTick()
            pendingRow?.let { record(it.first, it.second, it.third) }
            val o = opponent()
            if (o != null && modeIndex() == 0 && DuckDueller.bot?.toggled() == true) { Tune.firstHit(mc.thePlayer, o, selfHist, oppHist); Extras.tick(mc.thePlayer, o) }
            pendingRow = null
        } else {
            Tactics.stop()
            best.spaghetcodes.duckdueller.bot.player.Movement.learnedControl = false
            if (recFile != null && StateManager.state == StateManager.States.LOBBY) matchResult(null) // left without a result
        }
    }

    // ------------------------------------------------------------------ trainer files + auto start
    private var trainer: Process? = null

    /** Puts trainer.py and the .bat helpers next to the recordings (updated when the mod has a newer copy). */
    fun installTrainerFiles() {
        try {
            dir.mkdirs()
            for (name in listOf("trainer.py", "humanness.py", "setup_trainer.bat", "start_trainer.bat", "README.txt")) {
                val res = Learn::class.java.getResourceAsStream("/learn/$name") ?: continue
                val bytes = res.readBytes()
                val f = File(dir, name)
                if (!f.exists() || !f.readBytes().contentEquals(bytes)) f.writeBytes(bytes)
            }
        } catch (_: Exception) {}
    }

    /** Starts the trainer in the background when it's set up (venv made by setup_trainer.bat) and the option is on. */
    fun startTrainer() {
        if (DuckDueller.config?.learnAutoTrainer == false) return
        if (trainer?.isAlive == true) return
        val py = listOf(File(dir, "venv/Scripts/pythonw.exe"), File(dir, "venv/Scripts/python.exe"), File(dir, "venv/bin/python"))
            .firstOrNull { it.exists() } ?: return
        try {
            trainer = ProcessBuilder(py.absolutePath, "trainer.py").directory(dir)
                .redirectErrorStream(true).redirectOutput(File(dir, "trainer-output.txt")).start()
            Runtime.getRuntime().addShutdownHook(Thread { trainer?.destroy() })
        } catch (_: Exception) {}
    }
}
