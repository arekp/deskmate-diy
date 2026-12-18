# Raport treningu słowa budzącego

- Data: 2026-12-18 19:47
- Głosy syntezy: pl_gosia, pl_darkman, pl_mc_speech, en_libritts, en_lessac, en_amy, en_alan
- Okna treningowe: 5000 pozytywnych, 9041 negatywnych syntetycznych, 40000 z prawdziwej mowy (+ trudne przykłady)
- Próg: **0.64**, kolejnych ramek po 80 ms: **1**
- Pozytywne w strumieniu (odłożone, syntetyczne głosy): wykryte **99.4%**
- Fałszywe alarmy na prawdziwej mowie (LibriSpeech, 1.3 h, mówcy spoza treningu): **0.00 na godzinę** (cel ≤ 0.5)
- Odłożone okna negatywne powyżej progu: 0.204%
- Słowo: „Alfred” / „Alfredzie”
- **Symulacja telefonu** (dokładnie jak aplikacja: TFLite, strumień co 80 ms, wzmocnienie jak w `WakeGain`): wykryte 99%; nagrania ściszone o 24 dB: 99% bez wzmocnienia, 99% ze wzmocnieniem
- Rozmiar: slowo_budzace.json 2118 KB

Model jest trenowany na syntetycznych głosach. Prawdziwy test to robot na biurku: jeśli budzi się sam
– podnieś `threshold` w `slowo_budzace.json`; jeśli Cię nie słyszy – obniż go albo dodaj nagrania do `nagrania/`.
