# Changelog

## 1.4.2
- Sunrise build: players can now join with a plain Sunrise or vanilla Minecraft. 1.4.1 turned away anyone who didn't have KB Manhunt installed too ("Install these mods to join"); now only the host needs it.
- The Fabric jars are unchanged apart from the version number.

## 1.4.1
- The Fabric jars are unchanged from 1.4.0 apart from the version number.
- A build for Sunrise, the Rust rewrite of Minecraft: `kb-manhunt-1.4.1+26.3-sunrise-dev-2026-11-26-ba1f24e.smod`, for Minecraft 26.3 on Sunrise `dev-2026-11-26-ba1f24e`. Same commands, save files and win board as the Fabric jars.

## 1.4.0
- Renamed from PauseHunt to KB Manhunt (mod id `kbmanhunt`).
- Saved hunts, the win board file and tracker compasses from PauseHunt carry over automatically.
- The game refuses to start if the old PauseHunt jar is still installed alongside it.

## 1.3.1
- The win board only shows when someone asks for it: `/manhunt scoreboard` toggles it on your own sidebar.
- Worlds that had the 1.3.0 sidebar board lose it when they load.

## 1.3.0
- Win board: hunter and runner wins for everyone who has ever played, across all worlds, sorted by total wins.
- `/manhunt wins` lists the board in chat.
- When a hunt is won, everyone in it switches to spectator.
- Anyone who's out, or dead at the win, respawns where they died (same dimension) as a spectator.

## 1.2.0
- The head start defaults to 30 seconds. Older worlds still on the old default of 0 move up to 30.

## 1.1.0
- A pause freezes the whole world, and it heals itself and warns in chat if another mod overrides the freeze.
- During a pause, players' own timers stop too: potion effects, hunger, regeneration, fire, air and portals.
- Players caught mid-air hover in place, keeping their fall distance.
- Boats, minecarts and mounts are held in place, with no launch on resume.
- Open containers close when a pause starts.

## 1.0.0
- A disconnect pauses the hunt instead of counting as a loss.
- A hunt survives closing and reopening the world.
