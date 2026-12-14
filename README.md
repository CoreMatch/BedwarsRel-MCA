<div align="center">
  <img src="logo.png" alt="BedwarsRel-MCA" width="220">
  <h1>BedwarsRel-MCA</h1>
  <p><strong>BedwarsRel gameplay, connected to Arena settlement.</strong></p>
  <p><a href="./README.zh-CN.md">简体中文</a></p>
</div>

BedwarsRel-MCA is a MatchCore Arena fork of BedwarsRel for server operators who want familiar Bedwars gameplay with Arena result settlement. It combines asynchronous match snapshots with assignment-driven entry.

## Why BedwarsRel-MCA

- **Preserve the game.** Keep BedwarsRel gameplay while connecting completed matches to Arena settlement.
- **Capture a stable result.** Asynchronous snapshots and stable IDs identify the match being reported.
- **Persist every attempt.** A report ledger records submissions and tracks retries with backoff.
- **Bound stalled reports.** Dead letters have explicit limits and a replay path for operator action.
- **Enter by assignment.** MatchCore assignments guide players into the intended match.

## Learn more

- [Armorial Wiki](https://wiki.mcnb.dev/) — ecosystem documentation
- [Armorial Contract](https://github.com/CoreMatch/MC-Contract) — interface contracts
- [MatchCoreArena Server](https://github.com/CoreMatch/MatchCoreArena-Server) — settlement core
- [BedwarsRel upstream](https://github.com/BedwarsRel/BedwarsRel) — original project and upstream issues
- [This fork](https://github.com/CoreMatch/BedwarsRel-MCA/issues) — report fork-specific issues here

## Build from source

Use JDK 17 and Maven. Start from a full Git checkout so the dependency script can recover and checksum the four CraftBukkit build JARs.

```bash
bash build/get-dependencies.sh
mvn clean package
```

The shaded plugin is written to `plugin/target/BedwarsRel*.jar`. The build targets Java 8 bytecode and includes adapters for Minecraft 1.8 and 1.12.

## Compatibility and limits

Supports Minecraft 1.8.x and 1.12 only. If the bounded report buffer fills, overflow reports can be dropped.

## License and provenance

Licensed under [GPL-3.0](LICENSE). This repository is a fork of [BedwarsRel](https://github.com/BedwarsRel/BedwarsRel) and retains upstream attribution; fork-specific issues belong in this repository, not upstream.
