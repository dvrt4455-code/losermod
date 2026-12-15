losermod learning
=================

The bot records every match here (recordings/): mainly the opponent - a real player - every tick: how they move and
aim, what they hold and use (rod casts and hooks, bow shots, item switches, eating, potions, pearls), health on both
sides, and who won.

The trainer learns three things from the players who BEAT the bot (settings.json, "learn_from": "winners"; set it to
"all" to learn from everyone):
  aim    how they turn the camera in melee
  move   how they move in a fight: pushing in, backing off, strafing, jumping, sprinting
  rod    when they cast a rod, and how far ahead / how high they aim it (from casts that hooked)
Each sees the whole situation: distance, height, both players' movement, health, items, rods, hits and swings, the
last 2 seconds of the fight, and the duel mode.

Every 40 matches it trains the next part (aim, move, rod in turn) on everything recorded so far. While a new part is
being tested, each match the bot flips a coin: the kept setup or the new one. So both face the same kind of opponents
at the same times of day. Once the new one has 30 games, it's kept if it scored at least as well (hits landed vs
taken, and wins) as the kept setup over the same period, otherwise dropped. A kept part is the bar every later
version has to beat, so it only ever keeps changes that helped.

One-time setup
  1. Install Python from https://www.python.org/downloads/windows/ (tick "Add python.exe to PATH").
  2. Double-click setup_trainer.bat (installs PyTorch; uses your NVIDIA GPU if you have one).
  After that the trainer starts by itself with Minecraft (setting "Start Trainer With Minecraft").
  You can also run start_trainer.bat yourself to watch it.

What to look at
  status.txt           what it's doing right now
  trainer-output.txt   everything it did (when started by Minecraft)
  state.json           which parts are kept, which one is being tested, and how each one scored
  results.csv          every match: parts used, won (1/0), hits landed, hits taken

"none" means the normal hand-written behaviour for that part. In-game settings: the mod's config, category "Learning".
To start over, delete models/, state.json and active.json (keep recordings/ - that's the learning material).
