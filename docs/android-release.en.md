# Android releases

[Русский](android-release.md) · [Polski](android-release.pl.md)

Signed Android releases include ARM64 and ARMv7 APKs with the same application ID, `com.ailamp.app`. A 32-bit Android system needs ARMv7 even on a 64-bit CPU. ARMv7 Gradle debug builds use `com.ailamp.app.armv7test`; export profiles there and import them in the signed edition to migrate data.

The [release workflow](../.github/workflows/android-release.yml) packages and verifies both architectures and creates the GitHub release draft for a release tag. Keep the existing signing identity for upgrades. Before publishing, verify APKs and checksums, test an upgrade and clean install, and exercise text chat, voice and remote access.

See [release procedure details](android-release.md) and [local builds](building.md).
