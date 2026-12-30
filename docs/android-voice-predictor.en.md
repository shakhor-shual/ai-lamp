# Android voice predictor

[Русский](android-voice-predictor.md) · [Polski](android-voice-predictor.pl.md)

Opening voice mode starts predictor warm-up. It uses compatible language weights, the assistant's MyStyle phrase bank and recent completed turns from the current chat in SQLite. State belongs to the chat and assistant database.

When prerequisites are missing or prediction is late, the original user input proceeds to the model. An intro is recorded only after the synthesis queue accepts it. The Android package uses the same predictor engine as the desktop evaluation scripts.

See the [technical checks](android-voice-predictor.md) and [language packs](voice-language-packs.en.md).
