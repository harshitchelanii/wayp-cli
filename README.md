# Wayp-CLI

A lightweight terminal chat application written in C, with an Android app for the Bluetooth mesh mode.

This repo has three parts:

| Part | What it is |
|---|---|
| [`client.c`](client.c) / [`server.c`](server.c) | Classic client-server chat: one server, many clients connecting over TCP (LAN or internet), Wlan auto-discovery, or a paired Bluetooth address. |
| [`mesh.c`](mesh.c) | A standalone peer-to-peer mode: every running instance is an equal node over classic Bluetooth. No server, no pairing, no typed addresses — nodes auto-discover each other and flood messages so they can hop through multiple peers to reach ones out of direct range. |
| [`android/`](android/) | An Android app (Kotlin) implementing the same mesh protocol as `mesh.c`, so a phone can join the mesh alongside Linux nodes. |

## client.c / server.c — classic chat

### Features

- TCP client-server architecture, thread-per-client
- Username registration (server rejects empty/duplicate names)
- Public messages, `@username message` private messages
- Commands: `>users`, `>help`, `>whoami`, `>clear`, `>pong`
- Three ways to connect: direct TCP/Wlan discovery, or classic Bluetooth RFCOMM (build with `-DENABLE_BLUETOOTH`)

### Building

```bash
gcc server.c -o server -lpthread
gcc client.c -o client -lpthread
```

With Bluetooth support (requires `bluez-libs-devel` or equivalent):

```bash
gcc -DENABLE_BLUETOOTH server.c -o server -lpthread -lbluetooth
gcc -DENABLE_BLUETOOTH client.c -o client -lpthread -lbluetooth
```

### Running

```bash
./server
```

In another terminal (or another machine):

```bash
WAYP_SERVER=<host[:port]> ./client
```

## mesh.c — auto-discovery Bluetooth mesh

No server to start, no addresses to type. Every instance:

- Listens for incoming Bluetooth connections on a fixed RFCOMM channel
- Scans for nearby devices every ~12 seconds and connects to any it finds
- Floods chat messages to every connected peer, with a hop-count so a message can cross multiple peers to reach one outside direct range

```bash
gcc mesh.c -o mesh -lpthread -lbluetooth
./mesh
```

Both your laptop and your phone (via the Android app) need Bluetooth **discoverable**, not just scanning, to find each other — the app handles this automatically on launch.

## android/ — the mesh app

A Kotlin/Android Studio project implementing the same mesh protocol as `mesh.c`, so a phone can join the mesh. Open `android/` in Android Studio to build and run it; see [`android/app/src/main/java/com/wayp/cli/MeshService.kt`](android/app/src/main/java/com/wayp/cli/MeshService.kt) for the core logic (keeps the mesh alive in the background via a foreground service).

## Vision

Wayp-CLI aims to be a fast, extensible terminal chat application that also works with zero network infrastructure, over Bluetooth alone, while keeping the core lightweight.
