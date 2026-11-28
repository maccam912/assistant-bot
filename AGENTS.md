# Assistant Bot — Fabric Minecraft Mod

A server-side Fabric mod that provides a personal assistant bot using a visible server-side player.
The bot is driven by a tick-based state machine and supports task interrupts
(e.g., combat automatically saves/restores the previous task).

## Architecture

- **AssistantMod** — Entry point. Registers commands, tick handler, shutdown cleanup.
- **AssistantManager** — Singleton managing one bot per player (owner UUID → AssistantBot).
- **AssistantBot** — Core bot wrapping `BotPlayer`. Owns the state machine: ticks the
  current `BotTask`, detects combat interrupts via health-drop, saves/restores tasks.
- **BotTask** interface — Each task is a mini state machine with `tick()`, `onStart()`,
  `onStop()`, `getStatusString()`. Returns `TickResult` (CONTINUE / COMPLETE / FAILED).
- **Tasks**: IdleTask, FollowTask, MineTask, PlaceTask, DepositTask, CombatTask, PlanTask, BuildTask
- **ThinkTask** / `com.assistantbot.think` — TypeSafe System One fan-out decisions,
  bounded owner chat memory, persistent session goals/instructions, freeform block work, async requests polled on the server thread.
- **Utilities**: NavigationHelper (movement), LookHelper (yaw/pitch), InventoryHelper
  (equip/deposit), BlockHelper (break/place), ClaimGuard (claim & spawn protection checks)

## Build

```
./gradlew build
```

Output jar: `build/libs/assistant-bot-<version>.jar`

## Commands

| Command | Description |
|---------|-------------|
| `/assistant summon` | Spawn your personal bot (one per player; if you already have one, nothing spawns and you just get a Bot Remote if yours is missing) |
| `/assistant dismiss [target\|all]` | Remove your bot, a named/offline owner's bot (by owner name, `Bot_<owner>`, or UUID), or `all` (ops/console/RCON; also removes untracked bot players). `/assistant <player> dismiss` also works when `<player>` is offline, and vanilla `/kick Bot_<owner>` cleanly dismisses the bot |
| `/assistant list` | List all active bots (`Bot_<owner>`), whether their owner is online/offline, task status, and position; also flags untracked bot players |
| `/assistant follow` / `come` | Bot follows you |
| `/assistant stop` | Bot goes idle |
| `/assistant think` | Start TypeSafe reactive mode (default: follow; owner chat changes goals) |
| `/assistant think interval [seconds]` | Show/set active decision interval, 0.25–60 seconds |
| `/assistant think goal <instruction>` | Send an instruction to the active thinking bot without public chat |
| `/assistant mine <x> <y> <z>` | Mine block at position |
| `/assistant place <block> <x> <y> <z>` | Place a block |
| `/assistant deposit` | Deposit inventory into nearest container |
| `/assistant plan <description>` | Generate a build plan from LLM, returns plan ID |
| `/assistant execute <id>` | Execute a stored plan at bot's current position |
| `/assistant speed [blocks-per-second]` | Show or set build speed (minimum 0.25, no upper limit; default 20); active builds update immediately |
| `/assistant plans` | List all available build plans |
| `/assistant build <description>` | Plan + auto-execute (convenience shortcut) |
| `/assistant undo` | Undo the latest in-progress or completed build and restore replaced blocks |
| `/assistant import <url> <description>` | Import a VXB-2 plan from a URL |
| `/assistant status` | Show current task and position |
| `/assistant menu` | Open the click-to-control bot menu (chest GUI) |
| `/assistant remote` | Get a "Bot Remote" item — right-click it to open the menu |

## GUI (server-side, no client mod)

A point-and-click menu (`com.assistantbot.gui`) for non-CLI users. A vanilla compass
marked via `custom_data` ("Bot Remote") opens a `ChestMenu` on
right-click (`UseItemCallback`); clicks are caught in `clicked` and dispatched to
`BotActions` (shared with the commands). Build text is captured through an
`AnvilMenu` rename box. The remote is auto-given on `summon`, including a refused re-summon when the player has lost theirs.

## Design Decisions

- **Tick-driven state machine** (every 5 game ticks / ~250ms) — simple, predictable,
  easy to pause/resume by swapping the task reference.
- **Interrupt-via-boxing** — Combat interrupt saves current task, restores it after.
  No task queue needed.
- **Think mode owns combat** — ThinkTask bypasses automatic CombatTask interrupts so
  chat can change goals during combat. Protect mode also reacts locally to recent owner attacks. Goal/action/work/material/reply/target/threat questions run in one
  TypeSafe request. See [setup and behavior](docs/typesafe-think.md).
- **Think work is freeform** — Terrain/inventory snapshots supply bounded place/dig/pickup/move/craft choices. No build template or OpenRouter planner. Resource gathering retains the project; completion/release clears it.
- **Owner-attributed claim protection** — `ClaimGuard` checks vanilla world border & spawn protection, Patbox's Common Protection API (bundled via JiJ, automatically integrating Flan, GOML, FTB Chunks, etc.), and standard Fabric player events (`PlayerBlockBreakEvents`, `UseBlockCallback`, `AttackEntityCallback`) under the owner's UUID/name (online or offline). Builds and undos skip protected blocks and report how many were blocked.
- **Bots skip the login phase** — `BotPlayer` joins via `placeNewPlayer`, so mods that load player data at login
  (LuckPerms) would refuse it. `BotLoginPreparation` preloads the bot's LuckPerms user first (optional
  `compileOnly` API), and a disconnect during `placeNewPlayer` is deferred until the join finishes, then the bot is
  removed and the summon fails cleanly (`BotSpawnException`) instead of leaving an untracked player behind.
- **Server-side only** — All logic runs on the logical server. Works in singleplayer
  (which has an embedded server) and dedicated servers.
- **ServerPlayer-style actor** — `BotPlayer` extends Minecraft's `ServerPlayer`
  so it can be driven programmatically while still appearing to nearby clients.
  The "brain" is our task system.

## Tech Stack

- Minecraft 26.2
- Fabric Loader ≥0.19.3
- Fabric API (commands, lifecycle/player events)
- Common Protection API 2.0.0 (JiJ)
- LuckPerms API 5.4 (optional, `compileOnly`)
- Java 25

## Inspiration

Architecture inspired by [third-principles-bot](../third-principles-bot/) — a Rust/azalea
Minecraft bot with a similar BotMode enum, tick loop, and interrupt-via-boxing pattern.

### Important Notes
- Always use the internet for find examples or docs instead of decompiling or digging into library code locally. It's better to see how it's supposed to be done or how it has been done first. Ask the user before digging in to the source code of dependencies or decompiling stuff.
