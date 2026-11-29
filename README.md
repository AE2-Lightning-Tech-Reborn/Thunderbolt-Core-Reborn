# Thunderbolt Core Reborn

[简体中文](README_zh_CN.md)

Thunderbolt Core Reborn is the shared AE2 optimization and infrastructure layer for
AE2 Lightning Tech Reborn. It can also be installed as a standalone AE2 autocrafting
accelerator.

This is the **Minecraft 26.3 / NeoForge** branch. For Minecraft 1.20.1 and
Forge, see the
[`1.20.1`](https://github.com/AE2-Lightning-Tech-Reborn/Thunderbolt-Core-Reborn/tree/1.20.1) branch.

## Requirements

- Minecraft `26.3`
- NeoForge `26.3.0.118` (development baseline)
- Java `25`
- Applied Energistics 2 `26.3.2-alpha` · GuideME `26.3.7-alpha`

Install Thunderbolt Core Reborn and AE2 in the `mods` directory on both the client and
server.

[26.3 port and test notes (Chinese)](docs/port-26.3.md)

## Features

- faster AE2 autocrafting planning with ordered planner selection and native
  AE2 fallback
- batch dispatch, closed-loop crafting, time-wheel scheduling, and overloaded
  pattern support
- extension APIs for crafting providers, high-capacity channels, indexed
  storage cells, and eject endpoints
- max-flow channel allocation for compatible high-capacity networks
- optional compatibility hooks for Advanced AE, NeoECO, AE2 Crafting Tree,
  and ExtendedAE Plus; hooks load only when the corresponding mod is present

## Configuration

V2 improves feasible plans by preferring fewer recipe executions and may use different
available inventory to shorten a route. At equal execution counts, it only accepts
material savings without increasing another material's draw. This optimization is bounded
by the planning budget; it does not guarantee a globally optimal plan.

Common options are written to `config/thunderbolt-common.toml`:

- `planning.enableCpSatPlanner`: enables the experimental OR-Tools CP-SAT
  planner (default: `false`). When enabled, Thunderbolt downloads and verifies
  the matching native runtime at startup. If loading fails, the other planners
  remain available.
- `channel.mode`: controls max-flow channel allocation (default: `MOD`). `MOD`
  enables it when a loaded integration requests it, `DEVICE` also enables it
  for an opted-in device, and `ON` enables it whenever a controller is present.

Advanced planner diagnostics and safety limits can be set as JVM system
properties:

- `-Dthunderbolt.planningWarnMs=<ms>`: slow-planning warning delay (default:
  `2000`; legacy alias: `thunderbolt.watchdogMs`)
- `-Dthunderbolt.planningTimeoutMs=<ms>`: cooperative exit deadline (default:
  `3000`)
- `-Dthunderbolt.planningInterruptGraceMs=<ms>`: grace period before interrupt
  (default: `2000`)
- `-Dthunderbolt.planningStopGraceMs=<ms>`: total post-deadline grace before
  isolation (default: `5000`)
- `-Dthunderbolt.maxCraftSearchWork=<count>`: planner search-work budget
  (default: 4 × `thunderbolt.maxReachablePlanningWork`, i.e. `262144`)
- `-Dthunderbolt.maxCraftDepth=<count>`: planner depth limit
- `-Dthunderbolt.feasibleOptimizationStallMs=<ms>`: stop optional plan
  optimization once this long passes without cutting executions by 1%
  (default: `500`; `0` runs to the 2.8 s cap)

## Acknowledgements

Thanks to **AdUhTkJm**, author of [AW](https://github.com/AdUhTkJm/AW), for the
optimization research and comparison cases that informed our work on reducing recipe
executions. Thunderbolt's bounded proposals retain its own inventory and execution checks.

## Development

Build the distributable JAR:

```powershell
.\gradlew.bat build
```

Publish it to the local Maven repository:

```powershell
.\gradlew.bat publishToMavenLocal
```

- Version: `2.0.3+26.3`
- Maven coordinate: `com.moakiee.thunderbolt:thunderbolt:2.0.3+26.3`
- Distributable JAR: `build/libs/thunderbolt-2.0.3+26.3.jar`

Issues: [GitHub Issues](https://github.com/AE2-Lightning-Tech-Reborn/Thunderbolt-Core-Reborn/issues) ·
License: [GNU LGPL 3.0](LICENSE)
