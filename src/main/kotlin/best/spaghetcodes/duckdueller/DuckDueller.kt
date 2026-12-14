package best.spaghetcodes.duckdueller

import best.spaghetcodes.duckdueller.bot.BotBase
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.bots.Sumo
import best.spaghetcodes.duckdueller.bot.player.LobbyMovement
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.commands.ConfigCommand
import best.spaghetcodes.duckdueller.core.Config
import best.spaghetcodes.duckdueller.core.KeyBindings
import best.spaghetcodes.duckdueller.events.packet.PacketListener
import com.google.gson.Gson
import net.minecraft.client.Minecraft
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.common.event.FMLInitializationEvent

@Mod(
    modid = DuckDueller.MOD_ID,
    name = DuckDueller.MOD_NAME,
    version = DuckDueller.VERSION
)
class DuckDueller {

    companion object {
        const val MOD_ID = "duckdueller"
        const val MOD_NAME = "DuckDueller"
        const val VERSION = "0.1.0"
        const val configLocation = "./config/duckdueller.toml"

        val mc: Minecraft = Minecraft.getMinecraft()
        val gson = Gson()
        var config: Config? = null
        var bot: BotBase? = null

        fun swapBot(b: BotBase) {
            val old = bot
            if (old === b) return
            // Each bot has its own on/off switch: carry it over, or the new bot stays off and does nothing at all
            // (no moving, no attacking, no queueing) after switching bots in the config while the bot is on.
            val wasOn = old?.toggled() == true
            if (old != null) {
                if (wasOn) {
                    best.spaghetcodes.duckdueller.bot.player.Movement.clearAll()
                    best.spaghetcodes.duckdueller.bot.player.Mouse.stopLeftAC()
                    best.spaghetcodes.duckdueller.bot.player.Mouse.stopTracking()
                }
                old.setToggled(false)
                MinecraftForge.EVENT_BUS.unregister(old) // make sure to unregister the current bot
            }
            bot = b
            MinecraftForge.EVENT_BUS.register(b) // register the new bot
            if (wasOn) {
                b.setToggled(true)
                best.spaghetcodes.duckdueller.utils.ChatUtils.info("Switched bot to ${b.getName()} (still on)")
            }
        }
    }

    @Mod.EventHandler
    fun init(event: FMLInitializationEvent) {
        config = Config()
        config?.preload()

        ConfigCommand().register()
        KeyBindings.register()

        MinecraftForge.EVENT_BUS.register(PacketListener())
        MinecraftForge.EVENT_BUS.register(StateManager)
        MinecraftForge.EVENT_BUS.register(Mouse)
        MinecraftForge.EVENT_BUS.register(LobbyMovement)
        MinecraftForge.EVENT_BUS.register(KeyBindings)
        MinecraftForge.EVENT_BUS.register(best.spaghetcodes.duckdueller.core.StatsHud)
        MinecraftForge.EVENT_BUS.register(best.spaghetcodes.duckdueller.learn.Learn)
        best.spaghetcodes.duckdueller.learn.Learn.installTrainerFiles()
        best.spaghetcodes.duckdueller.learn.Learn.startTrainer()

        swapBot(config?.bots?.get(config?.currentBot ?: 0) ?: Sumo())
    }
}
