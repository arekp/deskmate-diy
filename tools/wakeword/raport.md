# Raport treningu słowa budzącego

- Data: 2026-12-14 14:07
- Głosy syntezy: pl_gosia, pl_darkman, pl_mc_speech, en_libritts, en_lessac, en_amy, en_alan
- Okna treningowe: 5000 pozytywnych, 9041 negatywnych syntetycznych, 40000 z prawdziwej mowy (+ trudne przykłady)
- Próg: **0.99**, kolejnych ramek po 80 ms: **3**
- Pozytywne w strumieniu (odłożone, syntetyczne głosy): wykryte **94.4%**
- Fałszywe alarmy na prawdziwej mowie (LibriSpeech, 1.3 h, mówcy spoza treningu): **nan na godzinę** (cel ≤ 0.5)
- Odłożone okna negatywne powyżej progu: 0.122%
- Słowo: „Alfred” / „Alfredzie”
- **Symulacja telefonu** (dokładnie jak aplikacja: TFLite, strumień co 80 ms, wzmocnienie jak w `WakeGain`): wykryte 95%; nagrania ściszone o 24 dB: 90% bez wzmocnienia, 90% ze wzmocnieniem
- Rozmiar: slowo_budzace.json 2116 KB

Model jest trenowany na syntetycznych głosach. Prawdziwy test to robot na biurku: jeśli budzi się sam
– podnieś `threshold` w `slowo_budzace.json`; jeśli Cię nie słyszy – obniż go albo dodaj nagrania do `nagrania/`.
