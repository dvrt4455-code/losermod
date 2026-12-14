losermod learning
=================

The bot records every match here (recordings/) - mainly the opponent, a real player: how they move and aim, what they
hold and use (rod casts and hooks, bow shots, item switches, eating, potions, pearls), health on both sides, and
who won. The trainer learns from that how humans aim and hands the bot a new model to try. After 30 games with it,
the trainer keeps it if the bot did at least as well as before (hits landed vs taken, and wins), otherwise it goes
back to the previous one. So it only keeps changes that helped.

One-time setup
  1. Install Python 3.12 from https://www.python.org/downloads/ (tick "Add python.exe to PATH").
  2. Double-click setup_trainer.bat (installs PyTorch; uses your NVIDIA GPU if you have one).
  After that the trainer starts by itself with Minecraft (setting "Start Trainer With Minecraft").
  You can also run start_trainer.bat yourself to watch it.

What to look at
  status.txt           what it's doing right now
  trainer-output.txt   everything it did (when started by Minecraft)
  state.json           which model is kept, which one is being tested, and how each one scored
  results.csv          every match: model, won (1/0), hits landed, hits taken

The first model comes after 50 recorded matches; a new one is tried every 40 matches after that.
"none" means the normal hand-written aim. The settings are in the mod's config, category "Learning".
To start over, delete models/, state.json and active.json (keep recordings/ - that's the learning material).
