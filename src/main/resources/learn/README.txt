losermod learning
=================

The bot records every match here (recordings/): mainly the opponent - a real player - every tick: how they move and
aim, what they hold and use (rod casts and hooks, bow shots, item switches, eating, potions, pearls), health on both
sides, and who won.

TACTICS (classic, the main part): in a fight, every 3 ticks the bot picks how to move (push in, push while strafing,
hold distance while strafing, back off), what to do when its next hit lands (keep pressing, W-tap, S-tap, block-hit,
long W-tap), whether to jump (stay grounded, jump in, jump-reset), whether to attack or hold fire (hit selecting), and
whether to use the sword only, the rod or the bow (decided out to 14 blocks). It sees the moment: the opponent's knockback and fall, whether they're on target with their aim, who
hit whom how recently, combos each way, sprint states, their click rhythm, rods, items in use, drops nearby, health,
the last 2 seconds, what it has seen of THIS opponent so far (how often they rod, strafe-switch, jump-reset, back off,
sprint, their share of the hits, how far they rod from), and your ping. It learns from its OWN fights what each choice
led to: hits landed minus taken over the next 1.5 s, plus how good the position it led to was (so it also learns
plays that pay off later). Three networks learn side by side; where they disagree it's unsure, and in explore matches
it tries things exactly there. In "explore" matches (settings.json "explore_share", 30% by default) it plays its usual style but tries other
options now and then - that's what it learns from; those matches never count for or against a model.

FIRST HIT + FINE TIMING (classic): the bot swings the very tick a fresh approach brings the opponent into reach, and
runs in sprinting. The exact timings of the techniques (how long a W-tap lets go of W, how soon after the hit, S-tap
length, block-hit length, jump-reset delay, strafe switching while backing off, first-hit settings) are tuned by
trying: every other test is a small timing change, kept only on a clear win.

WHAT WINNERS DO: from the players who beat the bot, the trainer reads which options they took in each situation
(pushing, strafing, backing off, W-/S-tapping, block-hitting, jump-resetting, holding fire, rodding). The tactics try
those first when exploring, so they find what works much faster.

Choices are also credited a little for how the whole match ended, not just the next 1.5 s.

It also learns aim from players who BEAT it (settings.json "learn_from": "winners"; "all" = everyone).

Every 40 matches it trains the next part (tactics, then aim, in turn) on everything recorded so far. Each match the bot
picks at random: plain hand-written play (a quarter of matches - the fixed yardstick), the kept setup, or the new part
being tested. So they all face the same kind of opponents at the same times of day.
  - A new part is kept only if, after 60 games, it beat the kept setup CLEARLY (not a lucky streak) and also beat
    plain hand-written play.
  - If the kept setup ever falls clearly below plain hand-written play, it goes back to hand-written and starts over.
So the bot can't slowly get worse through a chain of lucky-looking wins.

One-time setup
  1. Install Python from https://www.python.org/downloads/windows/ (tick "Add python.exe to PATH").
  2. Double-click setup_trainer.bat (installs PyTorch; uses your NVIDIA GPU if you have one).
  After that the trainer starts by itself with Minecraft (setting "Start Trainer With Minecraft").
  You can also run start_trainer.bat yourself to watch it.

What to look at
  report.txt           where the bot wins and loses exchanges (weak spots first), updated every 20 matches
  status.txt           what it's doing right now
  trainer-output.txt   everything it did (when started by Minecraft)
  state.json           which parts are kept, which one is being tested, and how each one scored
  results.csv          every match: parts used, won (1/0), hits landed, hits taken

"none" means the normal hand-written behaviour for that part. In-game settings: the mod's config, category "Learning".
To start over, delete models/, state.json and active.json (keep recordings/ - that's the learning material).
