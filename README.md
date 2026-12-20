# Thunderbolt Core Reborn

[简体中文](README_zh_CN.md)

Thunderbolt Core Reborn is the shared AE2 optimization and infrastructure layer for
AE2 Lightning Tech Reborn. It can also be installed as a standalone AE2 autocrafting
accelerator.

This is the **Minecraft Forge 1.20.1** branch. For Minecraft 1.21.1 and
NeoForge, see the [`main`](https://github.com/AE2-Lightning-Tech-Reborn/Thunderbolt-Core-Reborn/tree/main)
branch.

## Requirements

- Minecraft `1.20.1`
- Forge `47.1.3` or newer (not NeoForge)
- Java `17`
- Applied Energistics 2 `15.4.10`–`15.x`

Install Thunderbolt Core Reborn and AE2 in the `mods` directory on both the client and
server.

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

## Planner selection

In AE2 Lightning Tech, open **CPU Algorithm Selection** from the Tianshu controller
sidebar. Use the arrows to switch between **TB v2** and **TB v3**. The controller saves
the selection and applies it to new requests. New controllers default to TB v3.
Existing controllers keep their saved selection.

TB v3 compares routes and available stock within the search budget to reduce recipe executions.
For `CRAFT_LESS` orders, it reuses quantities already verified in the same calculation.

Both versions support automatic loop handling and exact large orders. When multiple
providers are online, the higher player priority wins. TB v3 takes precedence over
TB v2 at equal priority.

## Configuration

Common options are stored in `config/thunderbolt-common.toml`.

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
- `-Dthunderbolt.maxCraftSearchWork=<count>`: planner search-work budget (default:
  four times `thunderbolt.maxReachablePlanningWork`, or `262144`)
- `-Dthunderbolt.maxCraftDepth=<count>`: planner depth limit
- `-Dthunderbolt.feasibleOptimizationStallMs=<ms>`: stop optional optimization
  after this long without a 1% execution-count gain (default: `500`; `0` disables
  the stall cutoff, not the enclosing deadline)
- `-Dthunderbolt.maxConsumptionOptimizationNanos=<ns>`: total optional optimization
  allowance per calculation (default: `2800000000`; minimum: `1000000`). The
  enclosing deadline and shared work/probe budgets can stop it earlier.

## Acknowledgements

Thanks to **AdUhTkJm**, author of [AW](https://github.com/AdUhTkJm/AW), for the
optimization research and comparison cases that informed our work on reducing recipe
executions. Thunderbolt's bounded proposals retain its own inventory and execution checks.

## Development

Use JDK 17 to build the mod. Run the second command to publish it to your local Maven repository.

The [AWR benchmark adapter](scripts/awr-benchmark/README.md) supports v1–v3 datasets,
weighted multi-output recipes and explicit zero-cost tag transfers on Java 17.

```powershell
.\gradlew.bat build
.\gradlew.bat publishToMavenLocal
```

The default version comes from `mod_version` in [gradle.properties](gradle.properties).
- Maven coordinate: `com.moakiee.thunderbolt:thunderbolt-reborn-forge-1.20.1:<version>`
- Distributable JAR: `build/libs/thunderbolt-forge-1.20.1-<version>.jar`

The `-slim.jar` artifact does not contain the required MixinExtras jar-in-jar
dependency and is only an intermediate development artifact.

[Developer guide (Chinese)](docs/README.md) · [Planner benchmarks](scripts/planner-stress/README.md) · [Changelog (Chinese)](CHANGELOG.md)

Issues: [GitHub Issues](https://github.com/AE2-Lightning-Tech-Reborn/Thunderbolt-Core-Reborn/issues) ·
License: [GNU LGPL 3.0](LICENSE)
