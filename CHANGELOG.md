# Epoch Nexus release notes

## 0.1.0-beta.1

**First public beta**

An **Epoch Zone** lets part of your single-player world run in a different version of Minecraft. The other game renders its side of the boundary, and control follows you across it.

- The **Epoch Zone Tuner (Area)** has a purple amethyst needle. Use it to mark two opposite corners of a 3D region.
- The **Epoch Zone Tuner (Chunk)** has a white quartz needle. Use it to select the entire chunk column you’re standing in.

### Installation

Use Windows x64, Java 17 and two separate Forge profiles on the same computer. Install one matching JAR per profile.

| Minecraft | Forge | JAR |
| --- | --- | --- |
| 1.18.2 | 40.3.12 or newer in the 40.x series | `epoch_nexus-1.18.2-0.1.0-beta.1.jar` |
| 1.20.1 | 47.4.0 or newer in the 47.x series | `epoch_nexus-1.20.1-0.1.0-beta.1.jar` |

Back up your world first. Start both profiles under the same Windows account. Open a private single-player Overworld in one and leave the other at its title screen. Use a tuner to select the other profile and confirm. Press **X** to open **Epoch Zones** and manage the session.

### Profiles and saves

- You can also add and release individual chunk columns on the **Chunk Map** in **Epoch Zones**.
- Back up the complete main world after both clients exit. The world folder includes its column and box saves. Moving a world preserves its links to the registered profiles.
- Keep `nexus/instance.json` when moving a profile. Omit it when creating an independent copy. Concurrent clients cannot share a profile identity.

### Local connection

- The Win64 bridge waits for an authenticated frame connection before loading.
- Both clients verify each other and check the selected save before migration. The relay closes the old connections when permission is withdrawn.
- Window and GPU messages are checked against the paired process. Cross-zone screen events must match the current interaction and menu.
- Held movement keys are checked against each profile's bindings. Use matching movement bindings in both profiles for uninterrupted movement.
- An explicit disconnect pauses automatic reconnection for that instance during the current coordinator session.

### Known limits

The JARs bundle a Windows native library. Epoch Nexus can hide and restore its background game window and transfer focus between the two games. Borderless fullscreen also applies outside a session. GPU sharing requires a compatible adapter and driver. Launcher sandbox permissions may limit pairing or save access. See [Security, Privacy & Native Disclosure](SECURITY.md).
