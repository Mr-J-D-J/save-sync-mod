# SaveSync

Server-authoritative save snapshots, rollback and verification for **Minecraft 1.21.1** on
**NeoForge 21.1.268** (Java 21).

> Status: T1 baseline scaffold. The mod currently loads with an empty bootstrap entry point;
> gameplay, networking and storage logic are implemented by the feature owners.

## Requirements

- JDK 21 (`JAVA_HOME` must point at a JDK 21; the system default `java` on the author's machine is 8)
- Gradle wrapper 9.8.2 (bundled in `gradle/wrapper`; no system Gradle required)
- NeoForge 21.1.268 / Minecraft 1.21.1 (resolved by ModDevGradle 2.0.148)

## Build and test

PowerShell (adjust the JDK path if needed):

```powershell
$env:JAVA_HOME = 'D:\JDK\jdk-21.0.11.10-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

# Local network only: rewrite maven.neoforged.net / maven.parchmentmc.org to the NeoForged CDN.
.\gradlew.bat -I .\tools\init-mirrors.gradle --console=plain build
```

On a network that can reach `maven.neoforged.net` directly (e.g. GitHub Actions), drop the
`-I .\tools\init-mirrors.gradle` part:

```bash
./gradlew --console=plain build
```

Useful tasks: `test`, `jar`, `compileJava`, `runClient`, `runServer`, `--stop`.

Artifact: `build/libs/savesync-0.1.0.jar`.

## Layout

| Path | Purpose |
| --- | --- |
| `src/main/java/dev/savesync/SaveSyncMod.java` | `@Mod("savesync")` entry point (T1 placeholder) |
| `src/main/resources/META-INF/neoforge.mods.toml` | Mod metadata; expanded from `gradle.properties` |
| `src/test/java/` | JUnit 5 tests (`SmokeTest` proves the test toolchain and 1.21.1 metadata) |
| `tools/init-mirrors.gradle` | Local-only repository mirror rewrite (not used in CI) |
| `docs/` | Design, contract, test plan and evidence |
| `docs/logs/build-baseline.log` | Sanitized baseline build + test log |

## Version pins

| Property | Value |
| --- | --- |
| Minecraft | `1.21.1` |
| NeoForge | `21.1.268` |
| ModDevGradle | `2.0.148` |
| Gradle wrapper | `9.8.2` |
| Java / toolchain | `21` |
| modId / mod name | `savesync` / `SaveSync` |
| Package / entry point | `dev.savesync` / `dev.savesync.SaveSyncMod` |

`neoforge.mods.toml` keeps the explicit `modLoader="javafml"` + `loaderVersion` fields that
FML 4.x on 1.21.1 requires (they were only made optional in later NeoForge lines).

## Security

No tokens, secrets or environment dumps are stored in this repository. The GitHub token for
maintenance lives outside the working tree (`E:\save-sync-mod-secrets\`), and `.gitignore`
blocks common token/secret file patterns. Git access uses SSH.

## License

[MIT](LICENSE)
