# Raport treningu słowa budzącego

- Data: 2026-12-14 09:35
- Głosy: pl_gosia, pl_darkman, pl_mc_speech, en_libritts, en_lessac, en_amy, en_alan
- Okna treningowe: 3000 pozytywnych, 8750 negatywnych (20% odłożone do sprawdzenia)
- Próg: **0.950**, kolejnych ramek: 1
- Odłożone pozytywne wykryte: **85.2%**
- Odłożone negatywne z fałszywym alarmem: **0.343%** okien (okno = 80 ms kroku; ~154 na godzinę ciągłej mowy, przed wymogiem kolejnych ramek)
- Rozmiar: deskmate.json 2121 KB

Model jest trenowany na syntetycznych głosach. Prawdziwy test to robot na biurku: jeśli budzi się sam
– podnieś `threshold` w `deskmate.json`; jeśli Cię nie słyszy – obniż go albo dodaj nagrania do `nagrania/`.
