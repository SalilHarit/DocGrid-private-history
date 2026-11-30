# ADR-0002: Pin the M01 build toolchain

Status: Proposed for owner review | 2026-11-30 | DG-002 | NFR-05

Use Java language level 21 and verify the Windows setup with Eclipse Temurin 21.0.10+7. Use Spring Boot 4.2.0, the stable default listed by Spring Initializr at verification time. Use Gradle 9.9.3, the current patch release in the Gradle 9 line at verification time. Spring Boot 4.2 supports Java 21 and Gradle 9.x, and Gradle supports running on Java 21. DG-003 will pin the Spring Boot plugin, use its dependency BOM for managed dependencies, and set the Java toolchain and Gradle Wrapper.

Spring Boot 4.1 and Gradle 8.14 also offer compatible options. The project has no existing build that needs those versions, and the selected versions allow the project to follow the stable Spring Initializr defaults for Spring Boot with a current Gradle patch release. Recheck Java and Spring Boot compatibility and refresh the distribution checksum when changing the Gradle pin.

## Gradle Wrapper pin for DG-003

| Property | Value |
|---|---|
| Binary distribution | [gradle-9.9.3-bin.zip](https://services.gradle.org/distributions/gradle-9.9.3-bin.zip) |
| `distributionSha256Sum` | `4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b` |

## Windows host verification

| Check | Observed result |
|---|---|
| `java -version` and `javac -version` | Temurin OpenJDK 21.0.10+7 and javac 21.0.10 |
| `git --version` | 2.53.0.windows.1 |
| `wsl --list --verbose` | Ubuntu and Docker Desktop running on WSL2 |
| `docker version` | Docker Desktop 4.56.0 with Windows CLI and Linux engine both at 29.1.3 |
| `docker compose version` | v5.0.0-desktop.1 |
| `Get-CimInstance Win32_ComputerSystem` and `Get-PSDrive -Name C` | Hypervisor present, 15.1 GiB physical RAM and about 93 GiB free at verification time |
| `Get-FileHash -Algorithm SHA256` | Downloaded Gradle 9.9.3 binary ZIP matched the published SHA-256 |
| `gradle.bat --version` | Gradle 9.9.3 launched on Temurin Java 21.0.10 on Windows 11 amd64 |

DG-003 will verify the clean backend build. DG-004 and DG-005 will verify database and container integration. T14 remains pending.

## Sources

- [Spring Initializr metadata](https://start.spring.io/metadata/client)
- [Spring Boot 4.2 system requirements](https://docs.spring.io/spring-boot/4.2/system-requirements.html)
- [Gradle Java compatibility](https://docs.gradle.org/current/userguide/compatibility.html)
- [Gradle 9.9.3 release notes](https://docs.gradle.org/9.9.3/release-notes.html)
- [Published distribution checksum](https://services.gradle.org/distributions/gradle-9.9.3-bin.zip.sha256)
