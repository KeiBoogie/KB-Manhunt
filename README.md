# KB Manhunt

A server-side Minecraft manhunt mod for Fabric. Runners try to beat the game while hunters chase them with tracking compasses.

It's built for groups who host from their own game with **Open to LAN** (or e4mc) instead of running a dedicated server. Only the host needs it installed.

## What it does

- **Disconnects never lose the game.** If anyone in the hunt leaves, the whole hunt pauses until they're back, then counts down and carries on.
- **A pause freezes everything.** That includes players, mobs, the day/night cycle, furnaces, crops and water. It uses the same freeze as `/tick freeze`, and players caught mid-air hang in place.
- **Survives closing the world.** A hunt that was running when the world closed comes back paused and waits for everyone.
- **30-second head start by default.** Hunters are frozen while the runners get away.
- **Lives.** Runners can have more than one life.
- **Tracker compasses.** Hunters' compasses point at the nearest runner, or at one they pick.
- **Spectator after a win.** When a hunt is won, everyone in it switches to spectator. Anyone who died comes back where they died, also as a spectator.
- **Win board.** It keeps everyone's hunter and runner wins across every world. Anyone can pull it up on their own sidebar with `/manhunt scoreboard`.

## Requirements

- Minecraft Java 26.2 or 26.3. Use the jar built for your version.
- [Fabric Loader](https://fabricmc.net/use/) 0.20 or newer.
- [Fabric API](https://modrinth.com/mod/fabric-api).

Players who join don't need anything installed.

### Sunrise

There's also a build for [Sunrise](https://github.com/sunrise-org/sunrise), the Rust rewrite of Minecraft: the `.smod` file in each release. Its name says what it works on, for example `kb-manhunt-1.4.0+26.3-sunrise-dev-2026-11-26-ba1f24e.smod` is for Minecraft 26.3 on Sunrise `dev-2026-11-26-ba1f24e`, and only that Sunrise build. Its source is in [`sunrise/kbmanhunt`](sunrise/kbmanhunt).

## Commands

Commands marked **host** need operator rights (or cheats on, when hosting from your own game).

| Command | Who | What it does |
| --- | --- | --- |
| `/manhunt runner <players>` | host | Makes them runners |
| `/manhunt hunter <players>` | host | Makes them hunters |
| `/manhunt remove <name>` | host | Takes someone out of the hunt |
| `/manhunt start [seconds]` | host | Starts a hunt, with a head start (default 30) |
| `/manhunt pause` / `resume` / `stop` | host | Pauses, resumes or ends the hunt (`stop` counts as no win) |
| `/manhunt lives <1-10>` | host | Runner lives from the next hunt |
| `/manhunt headstart <seconds>` | host | Changes the default head start for this world |
| `/manhunt autoresume <true/false>` | host | Resume by itself once everyone is back (default on) |
| `/manhunt scoreboard` | anyone | Shows or hides the win board on your sidebar |
| `/manhunt wins` | anyone | Lists everyone's wins in chat |
| `/manhunt status` | anyone | Roles, lives, time, and whether the world is frozen |
| `/manhunt compass` | hunters | Gives you a tracker compass |
| `/manhunt track nearest` / `track <runner>` | hunters | Chooses who your compass points at |

## Files

- `world/kbmanhunt.json` stores the hunt in each world.
- `config/kbmanhunt-wins.json` stores the win board, shared by every world on that computer or server.

## Building

You need JDK 25.

```sh
./gradlew build                                                         # 26.3
./gradlew build -Pminecraft_version=26.2 -Pfabric_api_version=0.161.0+26.2  # 26.2
./build-both.sh                                                         # both jars and the Sunrise mod, into dist/
```

The Sunrise mod needs Rust and the Sunrise mod tool (`cargo sunrise-mod`); see [`sunrise/kbmanhunt`](sunrise/kbmanhunt).

## License

MIT
