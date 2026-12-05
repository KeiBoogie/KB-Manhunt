# KB Manhunt for Sunrise

The same manhunt as the Fabric mod at the top of this repository, as a native mod for
[Sunrise](https://github.com/sunrise-org/sunrise). It's made for one Sunrise build only:
**`dev-2026-11-26-ba1f24e`** (Minecraft 26.3), pinned in `sunrise-mod.toml`.

It runs inside the host's game when the world is opened to LAN; players join with an unmodded game. Commands,
save files (`<world>/kbmanhunt.json`, `config/kbmanhunt-wins.json`) and the win board are the same as the Fabric
mod's, so a world can move between the two.

## Building

```sh
cargo sunrise-mod check   # compile against the pinned game
cargo test                # the unit tests: save files, win board, helpers
cargo sunrise-mod build   # target/sunrise-mod/kbmanhunt.smod
```

`../../build-both.sh` builds it with the jars and copies it into `dist/` under its release name.

## Where it differs from the Fabric mod

Sunrise mods use hooks, not mixins, so a few things are done another way. The result for players should be the
same:

- **Paused players' own timers.** Fabric skips a paused player's tick. Here hunger, fire, air, healing and effect
  timers are saved when the pause starts and put back when it ends, and nobody can take damage while held.
- **Vehicles.** A held boat or mount is put back when its rider moves it, instead of the rider's steering being
  refused.
- **Portals.** A held player in a portal is stopped from travelling, instead of the portal timer stopping.
