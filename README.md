# AutoBuild Bridge

A Fabric client-side mod for Minecraft 1.21.1 that bridges Litematica placements with Baritone's auto-build.

## Requirements

- Minecraft 1.21.1
- Fabric Loader >= 0.17.3
- Fabric API
- [Litematica](https://www.curseforge.com/minecraft/mc-mods/litematica)
- [Baritone](https://github.com/cabaletta/baritone)
- Java 21

## Commands

All commands start with `/abuild`.

| Command | Description |
|---|---|
| `/abuild start [placement]` | Start building using Litematica placement #N |
| `/abuild pause` | Pause the current build |
| `/abuild resume` | Resume the paused build |
| `/abuild cancel` | Cancel the current build |
| `/abuild status` | Show current state |
| `/abuild humanize <true\|false>` | Toggle human-like movement settings |
| `/abuild orientation <true\|false>` | Toggle strict block orientation checking |
| `/abuild refreshmaterials` | Re-read material list from Litematica |
| `/abuild prep` | Apply recommended Baritone settings |
| `/abuild hudstate` | Show HUD debug info |
| `/abuild scrollup / scrolldown` | Scroll the HUD material list |

### Chest Refill Points

| Command | Description |
|---|---|
| `/abuild chest add <tag>` | Tag the block you're looking at as a refill chest |
| `/abuild chest remove <tag>` | Remove a chest tag |
| `/abuild chest list` | List all saved chest points |
| `/abuild chest scan <tag>` | Scan a specific chest's inventory |
| `/abuild chest scan all` | Scan all saved chests |

## HUD

Shows a live overlay with materials needed, how many you have in inventory, and how many are in scanned chests. Supports scrolling for long lists.

## Building

```bash
./gradlew build
```

Output jar will be in `build/libs/`.
