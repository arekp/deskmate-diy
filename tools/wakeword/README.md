# Słowo budzące „Alfred” / „Alfredzie”

Robot reaguje na swoje imię bez dotykania ekranu. Rozpoznawanie działa **w telefonie**: dźwięk nie jest
nigdzie wysyłany, dopóki nie padnie imię. Pomysł i cechy dźwięku: [openWakeWord](https://github.com/dscripka/openWakeWord)
(Apache 2.0) i projekt [Orbit](https://github.com/dinosaurmike/Orbit) (MIT).

Słowo zmieniasz w `train.py` (`POSITIVE`, `CONFUSABLE`) – po wypchnięciu GitHub Actions sam wytrenuje i zapisze
nowy model; aplikacja wczytuje zawsze `assets/wake/slowo_budzace.json`.

## Jak to działa

1. **Melspektrogram** co 80 ms (`melspectrogram.tflite` z openWakeWord).
2. **Odcisk dźwięku** – 96 liczb z ostatnich ~0,8 s (`embedding_model.tflite`, wytrenowany przez Google na
   ogromnej ilości mowy, wspólny dla wszystkich słów).
3. **Nasz klasyfikator** – mała sieć na 16 ostatnich odciskach (~1,3 s): „czy właśnie padło Alfred / Alfredzie?”.
   Wagi w `android/app/src/main/assets/wake/slowo_budzace.json`, liczone w czystym Kotlinie (`WakeModel.kt`).

Modele TFLite uruchamia środowisko z Usług Google Play, więc APK nie rośnie o bibliotekę.

## Trening (`train.py`)

Uruchamia go GitHub Actions (`.github/workflows/wakeword.yml`) przy zmianie plików w tym katalogu albo ręcznie
(zakładka Actions → wakeword → Run workflow). Lokalnie: `pip install -r requirements.txt && python train.py`.

- **Przykłady pozytywne:** syntezator Piper czyta „Alfred”, „Alfredzie”, „Hej, Alfredzie” polskimi
  i angielskimi głosami (w tym ~900 mówców LibriTTS), z różnym tempem, barwą, szumem i pogłosem.
- **Negatywne:** losowe polskie i angielskie zdania, imiona i słowa podobne („Albert”, „Albercie”, „Manfred”, „Alfa”, „alfabet”, „Olaf”),
  ucięte „Al…” oraz sam szum.
- **Próg** dobierany tak, żeby na odłożonych negatywach fałszywe alarmy były rzadsze niż ok. 1 na 500 okien.
  Wynik (skuteczność, fałszywe alarmy) trafia do `raport.md`.

Workflow sam zapisuje wynik w repo (assets + raport). Model z syntetycznych głosów to dobry początek;
jeśli robot reaguje za często albo za rzadko – zmień `threshold` w `slowo_budzace.json` (bez przebudowy modelu)
albo dołóż nagrania swojego głosu do `nagrania/pozytywne/*.wav` (16 kHz mono) i uruchom trening ponownie.
