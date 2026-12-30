# Predyktor głosowy na Androidzie

[English](android-voice-predictor.en.md) · [Русский](android-voice-predictor.md)

Otwarcie trybu głosowego rozpoczyna przygotowanie predyktora. Wykorzystuje on zgodne wagi językowe, zbiór zwrotów MyStyle danego asystenta i ostatnie zakończone wypowiedzi z bieżącego czatu w SQLite. Stan należy do czatu i bazy asystenta.

Gdy brakuje danych lub predykcja się spóźnia, wypowiedź użytkownika trafia do modelu. Wstęp jest zapisywany po przyjęciu przez kolejkę syntezy. Pakiet Android używa tego samego silnika co skrypty testowe na komputerze.

Zobacz [szczegóły techniczne](android-voice-predictor.md) oraz [pakiety językowe](voice-language-packs.pl.md).
