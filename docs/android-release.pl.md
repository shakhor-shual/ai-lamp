# Wydania na Androida

[English](android-release.en.md) · [Русский](android-release.md)

Podpisane wydania zawierają pakiety ARM64 i ARMv7 o tym samym identyfikatorze `com.ailamp.app`. System 32-bitowy wymaga ARMv7 także na procesorze 64-bitowym. Testowy wariant ARMv7 ma identyfikator `com.ailamp.app.armv7test`. Aby przenieść dane, wyeksportuj profile z wariantu testowego i zaimportuj je w podpisanym wydaniu.

[Proces wydawania](../.github/workflows/android-release.yml) buduje i weryfikuje obie architektury oraz tworzy szkic wydania GitHub dla tagu wersji. Zachowaj dotychczasowy klucz podpisu, aby umożliwić aktualizację. Przed publikacją zweryfikuj pakiety, sumy kontrolne, aktualizację, czystą instalację, czat tekstowy i głosowy oraz zdalny dostęp.

Zobacz [szczegółową procedurę](android-release.md) oraz [budowanie lokalne](building.pl.md).
