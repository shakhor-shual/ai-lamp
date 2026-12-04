# SoftEther for AI-Lamp

The native and Kotlin sources come from [SoftEther-Android-Module](https://github.com/hoang-rio/SoftEther-Android-Module) at commit `7310cb8`. The upstream license is included here. The Android service and Kotlin sources are under `app/src/main/java/vn/unlimit/softether`.

The ARM64 library shipped in `app/src/main/jniLibs` is built with NDK 27.0.12077973 for Android API 24. It dynamically links to the Chaquopy Python OpenSSL 3.5.9 libraries. To rebuild it, pass the NDK directory, the configured OpenSSL 3.5.9 include directory and an AI-Lamp APK containing the target Chaquopy libraries to `scripts/build_softether_native.sh`. With a fresh OpenSSL 3.5.9 source tree, run its Android ARM64 configure step and `make build_generated` to prepare the include directory.

The integration checks the configured SHA-256 leaf certificate fingerprint before sending VPN credentials. On first connection and after a certificate change, AI-Lamp displays the fingerprint for confirmation and saves the approved value in the profile. The certificate inspection connection ends before VPN authentication. The native connection must independently match the approved fingerprint. VPN profiles select explicit IPv4 routes, and only AI-Lamp uses those routes. The Virtual Hub needs to supply an IPv4 address over DHCP.
