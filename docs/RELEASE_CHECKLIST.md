# Oreveil Release Checklist

Use this checklist before publishing a public Oreveil jar.

## Build Gate

- Run `./gradlew clean buildAllTargets -q`.
- Confirm `build/libs/oreveil-<version>.jar` exists.
- Confirm the Gradle `verifyReleaseArtifact` task passes. It checks required plugin resources, Java 16 bytecode, and compile-only server dependency boundaries.
- Confirm `gradle.properties`, `README.md`, Modrinth, and Spigot release text all reference the same plugin version.

## Server Smoke Matrix

Test the universal jar on each advertised runtime before promoting a release:

| Runtime | Expected Transport | Required Result |
| --- | --- | --- |
| Paper 1.16.5 | ProtocolLib | `/oreveil doctor` shows ProtocolLib transport; diagnostics show chunk rewrite counters increasing with zero rewrite failures. |
| Paper 1.18.2 | ProtocolLib | `/oreveil doctor` shows ProtocolLib transport; diagnostics show chunk rewrite counters increasing with zero rewrite failures. |
| Paper 1.20.4 | ProtocolLib | `/oreveil doctor` shows ProtocolLib transport; diagnostics show chunk rewrite counters increasing with zero rewrite failures. |
| Paper latest 1.21.x | ProtocolLib | `/oreveil doctor` shows ProtocolLib transport; diagnostics show chunk rewrite counters increasing with zero rewrite failures. |
| Paper 26.x, when advertised | ProtocolLib | `/oreveil doctor` shows ProtocolLib transport; diagnostics show chunk rewrite counters increasing with zero rewrite failures. |
| Folia latest supported target | BlockUpdateSync | `/oreveil doctor` shows Folia and fallback transport; managed-world generation reports unsupported. |

## Gameplay Smoke

- Join with a clean client matching the server version.
- Run `/oreveil doctor`.
- Run `/oreveil diagnostics`, move across chunk borders, then run it again.
- Verify buried protected ores are hidden from the client.
- Verify legitimately exposed ore remains visible within the configured reveal range.
- Break blocks next to protected ore and confirm adjacent ore reveals without requiring relog.
- Place blocks, trigger fluid updates, explosions, piston movement, teleport, respawn, and world change paths.
- Confirm `/oreveil inspect` reports the expected classification and visible material.
- Confirm `/oreveil reload` keeps protection active and does not duplicate listeners or transport behavior.

## Managed World Smoke

- Keep `world-generation.enabled` disabled by default for public releases.
- Test managed world create, teleport, regenerate, delete, and default-world commands on Paper.
- Confirm regeneration refuses to operate on the primary world.
- Confirm regeneration refuses to run while players are inside the target world.
- Confirm world backups are created when `backup-on-regenerate` is enabled.
- Confirm Folia reports managed-world generation as unsupported.

## Release Notes

- State the tested server versions explicitly.
- State that ProtocolLib is recommended for Paper packet-level chunk rewriting.
- State that Folia uses fallback block-update sync and does not provide packet-level initial chunk rewriting.
- State any runtime where fallback activated unexpectedly.
- Include upgrade notes for new config keys and whether existing configs are automatically filled.
