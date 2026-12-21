package best.spaghetcodes.duckdueller.learn

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import net.minecraft.entity.player.EntityPlayer

/**
 * Fine timing of the techniques, tuned by the trainer (it tries small changes and keeps only clear wins), plus
 * first-hit timing: swing the very tick a fresh approach brings them into reach, sprinting for the extra knockback.
 * Names and defaults must match TUNE_SPACE in trainer.py.
 */
object Tune {
    val DEFAULTS = mapOf(
        "wtap_ticks" to 2.0, "wtap_delay" to 0.0, "stap_ticks" to 2.0, "longwtap_ticks" to 5.0,
        "blockhit_ms" to 85.0, "jumpreset_delay" to 0.0, "back_strafe_switch" to 15.0,
        "first_hit" to 1.0, "first_hit_gap" to 10.0, "first_hit_sprint" to 1.0,
        // Clip Style rod rhythm (ms gaps between rods, how long the rod is held, how close it still rods, and
        // whether it rods while being hit: rods only when its own hurt time is below rod_hurt_max)
        "rod_rhythm_far" to 220.0, "rod_rhythm_close" to 300.0, "rod_low" to 0.5, "rod_hold" to 70.0, "rod_back" to 70.0,
        "rod_close_min" to 2.5, "rod_close_closing" to 0.1, "rod_close_minp" to 0.4,
        // strafe-jumpers: wait for their jump to rod (path locked in the air), lead the sword aim in the air (share),
        // push in while they're airborne
        "rod_jump_wait" to 0.0, "air_lead" to 1.0, "air_push" to 1.0, "rod_hurt_max" to 6.0,
        // fight cycle (Plan): opener holding distance, rods before going in, opener time limit, entry jump crit,
        // how many ticks ahead the crit jump starts, hits taken in a row before resetting
        "opener_hold" to 6.5, "opener_rods" to 3.0, "opener_ms" to 1500.0, "opener_dist" to 4.5, "opener_dist_hit" to 3.5, "edge_push" to 1.0, "space_ticks" to 24.0, "swing_dist" to 4.0, "reach_cap" to 5.5, "meet_dist" to 4.0, "trade_window" to 12.0, "ping_space" to 4.0, "reach_margin" to 0.5, "rod_max" to 10.0, "rod_trip" to 5.0, "crit_entry" to 1.0, "crit_lead" to 7.0,
        "reset_hits" to 3.0, "low_hp" to 6.0, "def_gap" to 1.0, "gap_hp" to 10.0,
        // share of the hook-flight + ping lead the rod aim uses
        "rod_lead" to 0.8,
        // Extras: rush in after our rod hooks them (on/off, ticks to wait), dodge their rods (0 off, 1 strafe, 2 jump,
        // 3 both; how long), break their combo with a rod after this many hits in a row (6 = never)
        "rodhit_rush" to 1.0, "rodhit_delay" to 0.0, "rod_dodge" to 1.0, "dodge_ticks" to 5.0, "escape_hits" to 3.0,
        // clicking (Clip Style): centre CPS, a bit above the clips' 9-13
        "cps" to 13.0,
        // rod: ticks it may wait for the aim to catch up before casting, and how close is close enough (x half-width)
        "rod_wait" to 3.0, "rod_aim_tol" to 1.0,
        // anti-rush rod: how fast a rusher must close (blocks/tick), extra cast range past the safe minimum, share of
        // rushes it answers (never every time: unreadable)
        "ar_close" to 0.3, "ar_window" to 1.0, "ar_use" to 0.85,
        // arrows: juke this many ticks before this opponent usually lets go of a draw
        "juke_early" to 2.0,
        // close-range rod moments (closer than the safe distance): after our hit knocks them back, when they aren't
        // holding a sword, when they're turned away, right after their rod hooks us
        "rw_after_hit" to 1.0, "rw_after_ticks" to 5.0, "rw_not_sword" to 1.0, "rw_turned" to 1.0, "rw_rodded_back" to 0.0,
        // the clip cycle: S-tap after close sword hits (share, ms), how long a combo counts as ours (ticks), how far
        // our hit has to carry them before the combo-ending rod, how long a landed close rod keeps it on the sword
        "stap_close" to 0.75, "stap_ms" to 110.0, "combo_ticks" to 12.0, "combo_rod_dist" to 3.5, "rod_follow_ms" to 500.0,
        // close rods landing at least this often: no slow-down after a close miss (full rhythm). Someone walking in
        // without us landing anything gets a rod, not a step-in (1); their rod missing counts as an opening (0 = no)
        "rod_steady" to 1.0, "rush_max_dist" to 4.5, "rhythm_pause" to 0.0, "aggr_corner" to 1.0, "aggr_outreach" to 1.0, "aggr_whiff" to 0.0, "rod_fix_rate" to 0.3, "rod_close_ok" to 0.45, "walkin_rod" to 1.0, "entry_their_miss" to 0.0,
        "press" to 1.0, "press_rod_ahead" to 1.0, "press_hp_ahead" to 3.0, "ground_rod_behind" to 1.0, "ground_hp_behind" to 4.0, "press_pin" to 1.0, "open_on" to 1.0, "open_margin" to 0.0, "init_miss_close" to 1.0, "init_miss_far" to 0.4, "init_fade_ms" to 1500.0, "init_give" to 0.8, "init_step" to 0.8, "rod_score_fade_ms" to 1200.0, "rod_first" to 1.0, "rod_first_margin" to 1.0, "follow_in" to 1.0, "follow_dist" to 4.0, "no_mid_rod" to 0.0, "hit_out" to 1.0, "hit_out_hits" to 2.0, "hit_out_ticks" to 8.0, "close_norod" to 1.0, "close_norod_dist" to 3.5, "bow_entry_dist" to 9.0, "hit_out_diag" to 1.0, "chase_counter" to 1.0, "chase_dist" to 3.3, "norod_top" to 6.0, "norod_margin" to 0.5, "early_reel" to 1.0, "poke_entry" to 0.0, "outreach_step" to 0.0, "band_all" to 1.0, "follow_meet" to 1.0, "fight_dist" to 4.0, "close_pitch_clamp" to 1.0, "trade_follow" to 1.0, "follow_vs_rod" to 1.0, "hook_wait" to 1.0, "miss_hold_ms" to 600.0, "follow_max" to 8.0, "enter_max" to 5.0, "meet_max" to 4.6, "crit_max" to 4.6, "band_low_walk" to 4.0, "cast_recheck" to 1.0, "back_tap" to 1.0, "out_far" to 0.0, "no_backpedal" to 1.0, "backpedal_ticks" to 2.0, "backpedal_closing" to 0.08, "dodge_on_switch" to 1.0, "dodge_range" to 10.0, "dodge_cone" to 0.88, "rod_fast" to 1.0, "miss_pause" to 0.0, "rod_cancel_dist" to 3.8, "ride_always" to 1.0, "open_max" to 5.0, "open_cap" to 1.0, "open_len_cap" to 12.0, "open_rod" to 1.0, "bow_endgame" to 1.0, "bow_end_hp" to 6.0, "bow_end_min" to 7.0, "move_flow" to 1.0, "mv_strafe" to 0.4, "mv_head" to 0.35, "mv_zig" to 0.25, "press_rods" to 1.0, "rod_tempo" to 1.0, "tempo_min" to 1.0, "tempo_max" to 3.0, "rod_floor" to 6.0, "crit_after_rod" to 1.0, "fight_crit" to 0.0, "crit_fight_lead" to 4.0, "trade_out" to 0.0, "out_rod" to 1.0, "follow_sword" to 1.0, "follow_sword_ticks" to 16.0, "bow_zig" to 1.0, "zone_all" to 1.0, "blockhit_on" to 1.0, "blockhit_rate" to 0.55, "rush_hold" to 1.0, "rush_hold_closing" to 0.2, "rush_hold_max" to 9.5, "commit_fresh_only" to 0.0, "rush_reach" to 1.0, "rush_slack" to 3.0, "jump_reset" to 1.0, "jump_reset_rate" to 0.85, "jump_reset_jitter" to 0.0, "hit_strafe_flip" to 1.0, "escape_commit" to 0.0, "wall_look" to 1.0, "wall_look_dist" to 2.2, "wall_slide" to 1.0, "wall_slide_prio" to 12.0, "trade_rerod" to 1.0, "tac_neutral" to 1.0, "tac_move_max" to 9.0, "tac_free" to 1.0, "aim_speed" to 1.0, "border_aware" to 1.0, "border_margin" to 1.0, "border_escape" to 5.0, "rod_push" to 1.0, "rod_push_min" to 5.0, "rod_push_after" to 1.0, "rod_push_ticks" to 12.0, "cbreak" to 1.0, "cbreak_hits" to 2.0, "cbreak_ticks" to 14.0, "cbreak_switch" to 5.0, "cbreak_hitback" to 3.2, "orig_approach" to 0.0, "orig_rod_bands" to 0.0, "orig_rod_lo" to 5.7, "orig_rod_hi" to 6.5
    )
    /** A value spread around the tuned centre, so the rhythm isn't machine-regular. */
    fun jit(k: String, spread: Double): Int = Math.round(p(k) * (1.0 + (Math.random() * 2 - 1) * spread)).toInt().coerceAtLeast(20)
    private var params: Map<String, Double>? = null

    fun set(p: Map<String, Double>?) { params = p }
    fun active() = params != null
    fun p(k: String): Double = params?.get(k) ?: DEFAULTS[k] ?: 0.0
    fun i(k: String): Int = Math.round(p(k)).toInt()

    // ---- first-hit timing
    private var wasOnTarget = false

    /** Every tick of a classic match (with a tuned timing set in use). */
    fun firstHit(p: EntityPlayer, opp: EntityPlayer, self: List<Learn.Snap>, them: List<Learn.Snap>) {
        if (!active() || i("first_hit") == 0 || self.size < 2 || them.size < 2) { wasOnTarget = false; return }
        if (Mouse.holdFire || Mouse.isUsingProjectile() || Mouse.isUsingPotion() || p.isUsingItem) { wasOnTarget = false; return }
        // a fresh approach: nobody has been hit for a while
        val gap = i("first_hit_gap")
        var fresh = true
        for (k in 0 until minOf(gap, minOf(self.size, them.size) - 1)) {
            if (self[k].hurt > self[k + 1].hurt || them[k].hurt > them[k + 1].hurt) { fresh = false; break }
        }
        val mo = DuckDueller.mc.objectMouseOver
        val onTarget = mo?.entityHit === opp
        if (fresh) {
            val dx = them[0].x - self[0].x; val dz = them[0].z - self[0].z
            val d = Math.sqrt(dx * dx + dz * dz)
            // run in sprinting: the first hit then knocks them further (and they can't answer at once)
            if (i("first_hit_sprint") == 1 && d in 3.0..7.0 && !Movement.learnedControl && p.onGround) Movement.startSprinting()
            // the crosshair just reached them inside reach: swing now, not whenever the clicker comes round
            if (onTarget && !wasOnTarget) Mouse.leftClick()
        }
        wasOnTarget = onTarget
    }
}
