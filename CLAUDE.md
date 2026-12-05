# KB Manhunt: notes for Claude Code

This mod was built and tested in a claude.ai chat under the name PauseHunt, and renamed to KB Manhunt in 1.4.0. These notes carry over what that chat learned. Read them before changing anything.

## How it's used

- The owner (KeiBoogie) hosts manhunts for friends from his own game with Open to LAN or e4mc. There's no dedicated server, so the mod is **server-side only**: it runs inside the host's game, and players join with an unmodded client. Anything players see must use vanilla packets.
- They play **Java 26.2**, and 26.3 builds are kept working too. Bedrock friends may join through Geyser later; that isn't set up yet.
- He wants changes tested in a real game before he gets them (see Testing).

## Layout

- `src/main/java/dev/keiboogie/kbmanhunt/`
  - `KBManhunt.java`: entry point. Registers events and has static bridges the mixins call (`hunt()`, `held()`, `suspended()`, `holdsVehicle()`, `respawnAt()`). Also starts the dev self-test when `-Dkbmanhunt.selftest` is set.
  - `Hunt.java`: all hunt logic. That covers the phase (IDLE / RUNNING / PAUSED), roles, lives, pausing and resuming, the world freeze, holding players in place (anchors), tracker compasses, deaths, wins and spectating.
  - `HuntState.java`: what's saved per world in `world/kbmanhunt.json`. It's versioned, and `fillMissing()` upgrades old saves.
  - `HuntCommands.java`: `/manhunt`. Host commands need permission level 2.
  - `Wins.java`: the win board, shared by every world, in `config/kbmanhunt-wins.json`.
  - `mixin/`:
    - `EnderDragonFightMixin`: the dragon dying means the runners win.
    - `ServerGamePacketListenerImplMixin`: suspends players while paused, and holds vehicles.
    - `TickRateManagerMixin`: freezes vehicles that are carrying held players.
    - `ServerPlayerMixin`: makes players respawn where they died.
  - `SelfTest.java`: dev only, and left out of the jar by `build.gradle`.
- `src/compat/<mc version>/java/.../Compat.java`: the few calls whose names differ between 26.2 and 26.3. Only the folder for the version being built is compiled.
- `src/gametest/`: the real-client test. It's dev only and only exists with `-PclientTest`.
- `sunrise/kbmanhunt/`: the Sunrise port, in Rust. See the Sunrise section.

## Build

Needs **JDK 25**. Minecraft 26.x is unobfuscated, so the code uses Mojang's own names.

```sh
./gradlew build                                                            # 26.3 (the default in gradle.properties)
./gradlew build -Pminecraft_version=26.2 -Pfabric_api_version=0.161.0+26.2  # 26.2
./build-both.sh                                                            # both versions, jars copied into dist/
```

The jars come out as `kb-manhunt-<version>+<mc>.jar`. `build-both.sh` is a shell script, and it runs fine in Git Bash.

Method names change between versions, so check a signature before relying on it. Run `javap` on the merged jar Loom caches under `~/.gradle/caches/fabric-loom/<version>/`. For example, entity types live in `EntityTypes`, and `ResourceKey` uses `identifier()`, not `location()`.

## Testing

Run both kinds of test after any gameplay change. They print one line per check (`OK` or `FAIL`) and stop by themselves.

**Server self-test.** This runs on a dedicated dev server, using FakePlayers and real ticks. Add `-Pminecraft_version=26.2 -Pfabric_api_version=0.161.0+26.2` for 26.2.

```sh
rm -rf run-26.3/world && ./gradlew runServer -Pselftest=1   # state machine, wins, spectating, head start; leaves a paused hunt saved
./gradlew runServer -Pselftest=2                            # same world: reloads while paused, checks it picks up again
rm -rf run-26.3/world && ./gradlew runServer -Pselftest=3   # live world freeze: clocks, mobs, items, water, furnaces
```

The run folder needs two things first:

- `eula=true` in `run-<mc>/eula.txt`. This is the Minecraft EULA; the server won't start without it.
- `pause-when-empty-seconds=0` in `run-<mc>/server.properties`. Without it, the empty dev server pauses itself and the test hangs.

Look for lines starting `SELFTEST OK` and `SELFTEST FAIL`.

**Real-client test.** This opens a real game window that hosts a flat world opened to LAN, with a FakePlayer standing in for the hunter. It takes a few minutes; don't touch the window while it runs.

```sh
./gradlew runClientGameTest -PclientTest -Pminecraft_version=26.2 -Pfabric_api_version=0.161.0+26.2
```

What it covers:

1. Someone leaving pauses and freezes everything.
2. Pausing mid-fall, then fall damage afterwards.
3. Closing and reopening the world mid-hunt.
4. A boat held through a pause.
5. The win board, dying in the Nether and coming back there as a spectator, and a rematch.

Look for `CLIENTTEST OK`, `CLIENTTEST FAIL` and `CLIENTTEST FINISHED, N failures`. Screenshots go to `build/run/clientGameTest/screenshots/`.

On headless Linux it needs `xvfb-run` plus `LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe`; 26.3's client couldn't open a window that way, but Windows has no problem.

Last known results (1.4.0): self-test 54 / 13 / 49 OK on both 26.2 and 26.3; client test 130 OK, 0 failures, on 26.2.

## How it works, and traps already hit

- **Pausing.** A pause uses vanilla tick freezing, the same as `/tick freeze`, via `ServerTickRateManager.setFrozen`. That stops the clocks and every entity except players. `Hunt.keepWorldFrozen()` re-applies it every tick. If the world clock still moves, another mod is overriding the freeze, and the mod warns once in chat.
- **Suspending players.** Paused players are suspended by cancelling `ServerGamePacketListenerImpl.tickPlayer`, which is what vanilla does in a paused singleplayer game. That stops effects, hunger, regeneration, fire, air and portals.
- **Holding players in place.** Each player gets an anchor plus transient attribute modifiers: speed, jump and gravity at −100%. When an anchor is new, send `ClientboundUpdateAttributesPacket` *before* the teleport. Otherwise the client falls for one tick.
  - The client counts effect timers down by itself, so `leavePause()` resends effects with `ClientboundUpdateMobEffectPacket`.
  - Open containers are closed when a pause starts.
- **Vehicles.** The rider's client controls a boat or mount, so the server has to push back.
  - `handleMoveVehicle` only sends a correction when the packet actually moves the vehicle, and at most once a tick. The client answers every correction with another move packet, so correcting every packet ping-pongs forever.
  - Zero the vehicle's velocity on release. Otherwise speed built up while holding a key launches it on resume.
- **Win board.**
  - It's never put on the world's scoreboard. It's sent as packets to each player who runs `/manhunt scoreboard`.
  - Always send `METHOD_REMOVE` before `METHOD_ADD`. The client throws on a duplicate add, which disconnects the player.
  - The client keeps scoreboards on the connection, so the board survives respawning and changing dimension.
  - PauseHunt 1.3.0 left a `pausehunt_wins` objective in world scoreboards, and it's removed on load.
- **Respawning where you died.** This is a HEAD inject on `ServerPlayer.findRespawnPositionAndUseSpawnBlock`. It only applies when the player `isDeadOrDying()`, because the End exit portal calls the same method.
  - The game mode is set afterwards in `Hunt.onRespawn`.
  - The spot is saved in `HuntState.spectateAt`, so it survives closing the world while someone is on the death screen.
  - Y is clamped into the world, so a void death comes back at the bottom.
- **Saved data.**
  - Every new `HuntState` field needs a default, and `fillMissing()` must cope with old saves (bump `CURRENT_VERSION` when a default's meaning changes).
  - Leftovers from PauseHunt are handled:
    - `Hunt.adoptOldFile` moves `pausehunt.json` and `pausehunt-wins.json` to their new names.
    - `OLD_TRACKER_TAG` keeps old compasses working.
    - `"breaks": {"pausehunt": "*"}` in `fabric.mod.json` stops both being installed at once.
- **Self-test hooks.** `Hunt.lookup` and `Hunt.onlinePlayers` can be swapped so the self-test can use FakePlayers. FakePlayers don't fire join events, so the tests call `onJoin` themselves.

## Release

1. Bump `mod_version` in `gradle.properties`, and `version` in `sunrise/kbmanhunt/sunrise-mod.toml` and `Cargo.toml` to match (`build-both.sh` refuses a mismatch). Add an entry to `CHANGELOG.md`.
2. Run both tests, on 26.2 at least, and `cargo test` in `sunrise/kbmanhunt`.
3. Run `./build-both.sh`. It puts three files in `dist/`, plus `release-notes.md`, a table of what each file works on:
   - `kb-manhunt-<version>+26.3.jar` and `kb-manhunt-<version>+26.2.jar` (Fabric)
   - `kb-manhunt-<version>+26.3-sunrise-dev-2026-11-26-ba1f24e.smod` (Sunrise; the name gives the Minecraft version and the Sunrise build)
4. Publish a GitHub release with all of them, for example `gh release create v1.4.0 dist/*.jar dist/*.smod --notes-file dist/release-notes.md`. Every release must carry the `.smod` and its line in the notes.

## Sunrise

[Sunrise](https://github.com/sunrise-org/sunrise) is Minecraft 26.3 rewritten in Rust. It can't load Java mods, so `sunrise/kbmanhunt` is a separate port of the same mod: a native Sunrise mod (a `.smod`, which is a source package the launcher compiles on each player's computer).

- **Pinned build.** It is made for Sunrise `dev-2026-11-26-ba1f24e` only: `[native] sunrise = "ba1f24e4ad41246b558230aa665539dc768b1287"` in `sunrise-mod.toml`. `build-both.sh` names the file after `SUNRISE_TAG`; change both together. To move to a newer Sunrise, use `cargo sunrise-mod pin`, then fix whatever no longer compiles.
- **Files.** `src/hunt.rs` is `Hunt.java`, `state.rs` is `HuntState.java`, `wins.rs` is `Wins.java`, `commands.rs` is `HuntCommands.java`, and `lib.rs` holds the hooks (the mixins' and `KBManhunt.java`'s job). The save files use the same JSON as the Java mod, so a world can move between the two; the unit tests read files the Java mod wrote.
- **Tooling.** Needs Rust (rustup) and the mod tool in `~/.sunrise/bin` (`cargo sunrise-mod`), which isn't on PATH permanently: `build-both.sh` adds it. `cargo sunrise-mod check` compiles against the pinned game; `cargo sunrise-mod build` packs `target/sunrise-mod/kbmanhunt.smod`. `.sunrise/` (the SDK) and `target/` aren't committed.
- **Windows build trap.** The build needs MinGW (`dlltool`, `as`) inside the rustup toolchain `1.99.1-x86_64-pc-windows-gnu`, which rustup doesn't ship. On this machine `~/.rustup/toolchains/1.99.1-x86_64-pc-windows-gnu/mingw64` is a junction to the Sunrise launcher's copy in `%APPDATA%/horizon-launcher/rust/1.99.1-x86_64-pc-windows-gnu/mingw64`. Symptoms without it: "dlltool.exe: program not found", or "libgcc_s_seh-1.dll is missing".
- **How it differs.** Sunrise mods use hooks, not mixins:
  - All state lives in a global `Mutex`, taken with `try_lock` (`with_hunt`), because something the hunt does can fire a hook again in the same call.
  - The world freeze runs `tick freeze` through `run_command`. Titles also go through `/title`, targeting the player's UUID.
  - Paused players can't be skipped, so their hunger, fire, air, health and effects are snapshotted at pause and restored on resume (effects are removed, then added again, since adding only lengthens). Damage, interactions, breaking blocks and portal travel are cancelled for held players.
  - Held vehicles are teleported back when they move. Players are teleported back only past 0.2 blocks, so a fall isn't reset.
  - `dragon_fight_won` gets a read-only host, so it sets a flag and the next server tick ends the hunt.
  - The win board uses the per-player sidebar (`PlayerRef::set_sidebar`), not scoreboard packets.
- **`side = "server"`.** Keep it that way. With `"both"`, Sunrise sends joining players the mod list and turns away anyone without KB Manhunt, stock Sunrise and vanilla Minecraft alike (1.4.1 had this bug). A `"server"` mod is never listed and still runs in the host's game. It only works while the mod declares nothing clients need (blocks, items, entities, synced attachments, network channels, client hooks); the game refuses to load it otherwise.
- **Titles** go through `/title <name>`. A UUID doesn't work there: the command parser treats it as "any entity" and `/title` only takes players (vanilla does the same).
- **Testing.** There's no automated test yet; it was tested by hand in a real game with `sunrise-ctl`, which scripts a running Sunrise (`sunrise-ctl help`). It ships in the Sunrise install, `%APPDATA%/sunrise/launcher/versions/dev-2026-11-26-ba1f24e/`, and the launcher's prepared resources are under `.local/launcher-prepared/<hash>/resources` there (never download Mojang's files yourself). Recipe:
  1. With `~/.sunrise/bin` and the toolchain's `mingw64/bin` on PATH: `cargo sunrise-mod run --resources <resources> -- --control --control-socket <dir>/host.sock --game-dir <dir>/host-game --world MHTest --name Host`. This links the mod into a copy of the game at `target/sunrise-mod/run/app/sunrise-client.exe`.
  2. `sunrise-ctl --socket <host.sock> lan open` gives the port. A second player is `sunrise-ctl --socket <guest.sock> launch --game <that exe> --resources <resources> --game-dir <dir>/guest-game --server 127.0.0.1:<port> --name Runner`. Use the launcher's stock `sunrise-client.exe` (in the version folder) as the guest's `--game`, not the mod-linked copy, so the test sees what friends see.
  3. Drive both with `command`, `messages` (chat, title, action bar), `lan status` (every player's position, health, food, game mode), `hold w 3`, `disconnect` / `connect`, `respawn`, `quit`. `state` doesn't list mod sidebars or vehicles; take a `screenshot`, and track a boat with `execute as Runner on vehicle run data get entity @s Pos`. In Git Bash, `chat "/..."` gets turned into a file path; use `command`.
  - Last results (2026-12-05): head start and compass, disconnect pause and world freeze, auto-resume, pause mid-fall then fall damage, effect timers restored, out and win, spectator respawn where you died (also in the Nether), win board sidebar and file, rematch, titles, boat held with no launch on resume, close and reopen mid-hunt. All passed.
## A new Minecraft version

1. Look up the matching Fabric API (and Loom, if needed) on https://fabricmc.net/develop.
2. Update `gradle.properties` and the 26.2 line in `build-both.sh`.
3. Copy the nearest `src/compat/<version>` folder and fix whatever no longer compiles.
4. Run both tests.
