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
               val arrow: Int = 0, val thrown: Int = 0)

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
            if (e in shotArrow) 1 else 0, threw[e] ?: 0)
    }

    // ------------------------------------------------------------------ capture (once per tick)
    private var capturedTick = -1
    private val selfHist = ArrayList<Snap>() // newest first, up to 8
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
        selfHist.add(0, s); if (selfHist.size > 8) selfHist.removeAt(8)
        oppHist.add(0, t); if (oppHist.size > 8) oppHist.removeAt(8)
        // hits (for the results): a fresh hurt animation, while close
        val dist = sqrt((s.x - t.x) * (s.x - t.x) + (s.z - t.z) * (s.z - t.z))
        if (dist < 6.0) {
            if (o.hurtTime > oppHurtLast) hitsLanded++
            if (p.hurtTime > selfHurtLast) hitsTaken++
        }
        oppHurtLast = o.hurtTime; selfHurtLast = p.hurtTime
        record(tick, s, t)
    }

    // ------------------------------------------------------------------ features (keep identical to trainer.py)
    const val N_FEATURES = 18

    private fun wrap(a: Double): Double { var v = a % 360.0; if (v >= 180.0) v -= 360.0; if (v < -180.0) v += 360.0; return v }

    /**
     * s[0] = subject now, s[1] = a tick ago ... (at least 5); t likewise for the one they're fighting.
     * sinceSwing = ticks since the subject last started a swing.
     */
    fun features(s: List<Snap>, t: List<Snap>, sinceSwing: Int): DoubleArray {
        val f = DoubleArray(N_FEATURES)
        val ex = s[0].x; val ey = s[0].y + 1.62; val ez = s[0].z
        val dx = t[0].x - ex; val dz = t[0].z - ez; val dy = t[0].y + 1.2 - ey
        val h = sqrt(dx * dx + dz * dz).coerceAtLeast(1e-6)
        val yawTo = Math.toDegrees(atan2(dz, dx)) - 90.0
        val pitchTo = -Math.toDegrees(atan2(dy, h))
        f[0] = wrap(yawTo - s[0].yaw) / 30.0
        f[1] = (pitchTo - s[0].pitch) / 30.0
        f[2] = h / 6.0
        f[3] = (t[0].y - s[0].y) / 2.0
        val yr = Math.toRadians(s[0].yaw.toDouble())
        val fx = -sin(yr); val fz = cos(yr)
        val svx = s[0].x - s[1].x; val svz = s[0].z - s[1].z
        f[4] = (svx * fx + svz * fz) * 5.0
        f[5] = (svx * fz - svz * fx) * 5.0
        val rx = dx / h; val rz = dz / h
        val tvx = t[0].x - t[1].x; val tvz = t[0].z - t[1].z
        f[6] = (tvx * rx + tvz * rz) * 5.0
        f[7] = (-tvx * rz + tvz * rx) * 5.0
        f[8] = (-svx * rz + svz * rx) * 5.0
        // the subject's own recent turning (2-tick averages: server look updates are bursty)
        f[9] = wrap((s[0].yaw - s[2].yaw).toDouble()) / 2.0 / 10.0
        f[10] = (s[0].pitch - s[2].pitch) / 2.0 / 10.0
        f[11] = wrap((s[2].yaw - s[4].yaw).toDouble()) / 2.0 / 10.0
        f[12] = (s[2].pitch - s[4].pitch) / 2.0 / 10.0
        f[13] = if (s[0].ground) 1.0 else 0.0
        f[14] = if (t[0].ground) 1.0 else 0.0
        f[15] = s[0].hurt / 10.0
        f[16] = t[0].hurt / 10.0
        f[17] = sinceSwing.coerceIn(0, 20) / 20.0
        return f
    }

    // ------------------------------------------------------------------ the model
    private class Net(val mean: DoubleArray, val std: DoubleArray, val layers: List<Pair<Array<DoubleArray>, DoubleArray>>) {
        fun run(x0: DoubleArray): DoubleArray {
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

    private var net: Net? = null
    var modelName = "none"; private set
    private var activeMtime = -1L
    private var activeCheckAt = 0L
    private val rng = Random()

    private fun arr(j: com.google.gson.JsonArray) = DoubleArray(j.size()) { j[it].asDouble }

    /** Re-reads active.json when it changed (every few seconds at most) and loads the model it names. */
    fun refreshModel() {
        val now = System.currentTimeMillis()
        if (now < activeCheckAt) return
        activeCheckAt = now + 5000
        val f = File(dir, "active.json")
        if (!f.exists()) { if (net != null) { net = null; modelName = "none" }; return }
        if (f.lastModified() == activeMtime) return
        activeMtime = f.lastModified()
        try {
            val name = JsonParser().parse(f.readText()).asJsonObject.get("model")?.asString ?: "none"
            if (name == "none") { net = null; modelName = "none"; return }
            val mf = File(dir, "models/$name.json")
            val j = JsonParser().parse(mf.readText()).asJsonObject
            val layers = j.getAsJsonArray("layers").map { lj ->
                val lo = lj.asJsonObject
                val w = lo.getAsJsonArray("w").map { arr(it.asJsonArray) }.toTypedArray()
                Pair(w, arr(lo.getAsJsonArray("b")))
            }
            val n = Net(arr(j.getAsJsonArray("mean")), arr(j.getAsJsonArray("std")), layers)
            if (!selfTest(j, n)) {
                ChatUtils.info("Learned aim: model $name failed its check (features don't match), not using it")
                net = null; modelName = "none"; return
            }
            net = n; modelName = name
            ChatUtils.info("Learned aim: using model $name")
        } catch (e: Exception) {
            net = null; modelName = "none"
            ChatUtils.info("Learned aim: couldn't load the model (${e.message})")
        }
    }

    /** The trainer stores raw situations with the features and outputs it computed: ours must match. */
    private fun selfTest(j: JsonObject, n: Net): Boolean {
        val tests = j.getAsJsonArray("tests") ?: return false
        for (tj in tests) {
            val t = tj.asJsonObject
            fun snaps(a: com.google.gson.JsonArray) = a.map { s ->
                val v = arr(s.asJsonArray)
                Snap(v[0], v[1], v[2], v[3].toFloat(), v[4].toFloat(), v[5] > 0.5, v[6].toInt(), false, false, false, false)
            }
            val f = features(snaps(t.getAsJsonArray("s")), snaps(t.getAsJsonArray("t")), t.get("since").asInt)
            val fe = arr(t.getAsJsonArray("f"))
            for (i in f.indices) if (Math.abs(f[i] - fe[i]) > 1e-3) return false
            val out = n.run(fe)
            val oe = arr(t.getAsJsonArray("out"))
            for (i in oe.indices) if (Math.abs(out[i] - oe[i]) > 1e-3) return false
        }
        return true
    }

    private var aimedTick = -1
    private var noiseYaw = 0.0
    private var noisePitch = 0.0

    /**
     * The model's camera turn for this tick (yaw, pitch in degrees), or null to use the normal aim: no model, too
     * far for melee, or already turned this tick.
     */
    fun aimStep(): FloatArray? {
        if (DuckDueller.config?.learnedAim == false) return null
        refreshModel()
        val n = net ?: return null
        val p = mc.thePlayer ?: return null
        capture()
        if (selfHist.size < 5 || oppHist.size < 5) return null
        val f = features(selfHist, oppHist, p.ticksExisted - selfLastSwing)
        if (f[2] * 6.0 > 6.0 || Math.abs(f[0] * 30.0) > 100.0) return null // melee, roughly facing them
        if (p.ticksExisted == aimedTick) return floatArrayOf(0f, 0f) // the turn for this tick is done
        aimedTick = p.ticksExisted
        val o = n.run(f)
        val temp = (DuckDueller.config?.learnedAimRandomness ?: 100) / 100.0
        // human wobble drifts (a hand doesn't shake randomly every 50 ms): smoothed noise, not fresh each tick
        noiseYaw = 0.75 * noiseYaw + 0.66 * rng.nextGaussian()
        noisePitch = 0.75 * noisePitch + 0.66 * rng.nextGaussian()
        var dyaw = (o[0] + exp(o[2].coerceIn(-5.0, 2.0)) * noiseYaw * temp) * 10.0
        var dpitch = (o[1] + exp(o[3].coerceIn(-5.0, 2.0)) * noisePitch * temp) * 10.0
        // keep it on them: the model gives the human style of turning, but if that would leave the crosshair off
        // their hitbox, pull most of the way back on (the first models copied human aim lagging behind and missed)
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

    // ------------------------------------------------------------------ recording
    private val rows = StringBuilder()
    private var recFile: File? = null
    private var hitsLanded = 0
    private var hitsTaken = 0
    private var matchModel = "none"
    private var lastFlush = 0L

    private fun snapCsv(s: Snap) = "%.3f,%.3f,%.3f,%.2f,%.2f,%d,%d,%d,%d,%d,%d,%d,%d,%.1f,%d,%.2f,%.2f,%.2f,%d,%d".format(java.util.Locale.ROOT,
        s.x, s.y, s.z, s.yaw, s.pitch, if (s.ground) 1 else 0, s.hurt, if (s.swing) 1 else 0,
        if (s.sprint) 1 else 0, if (s.sneak) 1 else 0, if (s.block) 1 else 0,
        s.item, s.use, s.hp, s.hook, s.hookX, s.hookY, s.hookZ, s.arrow, s.thrown)

    private fun record(tick: Int, self: Snap, opp: Snap) {
        if (DuckDueller.config?.learnRecord == false) return
        if (StateManager.state != StateManager.States.PLAYING) return
        if (recFile == null) startRecording()
        rows.append(tick).append(',').append(snapCsv(self)).append(',').append(snapCsv(opp)).append('\n')
        val now = System.currentTimeMillis()
        if (now - lastFlush > 5000) flush()
    }

    private fun startRecording() {
        val d = File(dir, "recordings"); d.mkdirs()
        val name = "match-" + SimpleDateFormat("yyyyMMdd-HHmmss").format(Date()) + ".csv.part"
        recFile = File(d, name)
        hitsLanded = 0; hitsTaken = 0
        matchModel = modelName
        val cols = listOf("x", "y", "z", "yaw", "pitch", "ground", "hurt", "swing", "sprint", "sneak", "block",
            "item", "use", "hp", "hook", "hookx", "hooky", "hookz", "arrow", "thrown")
        rows.setLength(0)
        rows.append("# losermod-learn v2 model=").append(modelName).append(" bot=").append(DuckDueller.bot?.javaClass?.simpleName ?: "?").append('\n')
        rows.append("tick,").append(cols.joinToString(",") { "b_$it" }).append(',').append(cols.joinToString(",") { "h_$it" }).append('\n')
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

    @SubscribeEvent
    fun onTick(ev: TickEvent.ClientTickEvent) {
        if (ev.phase != TickEvent.Phase.START) return
        if (mc.thePlayer == null || mc.theWorld == null) { if (recFile != null) matchResult(null); return }
        if (StateManager.state == StateManager.States.PLAYING) capture()
        else if (recFile != null && StateManager.state == StateManager.States.LOBBY) matchResult(null) // left without a result
    }

    // ------------------------------------------------------------------ trainer files + auto start
    private var trainer: Process? = null

    /** Puts trainer.py and the .bat helpers next to the recordings (updated when the mod has a newer copy). */
    fun installTrainerFiles() {
        try {
            dir.mkdirs()
            for (name in listOf("trainer.py", "setup_trainer.bat", "start_trainer.bat", "README.txt")) {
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
