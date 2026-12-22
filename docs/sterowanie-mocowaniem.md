# Sterowanie mocowaniem (głową robota)

Mocowanie to ruchoma głowa na dwóch osiach. Wybrany Anker 313 jest ładowarką Qi bez magnesów. Telefon podpiera półka, a dociska go osobny pierścień magnesów w kasku. Szczegóły mechaniki: [CAD](../hardware/cad/README.md).

```
          telefon (ekran = twarz)
         ┌──────────────────┐
         │   ◉        ◉     │
         └────────┬─────────┘
          pad Qi + uchwyt
                  │
         ┌────────┴────────┐   ← oś TILT (pochylenie góra/dół) – serwo w jarzmie
         │     jarzmo      │
         └────────┬────────┘
                  │            ← oś PAN (obrót lewo/prawo) – serwo w podstawie
        ══════════╧══════════  łożysko obrotowe (dźwiga ciężar, serwo tylko obraca)
             PODSTAWA (ESP32, zasilanie)
```

## Trzy poziomy sterowania

1. **Telefon decyduje, *gdzie* patrzeć** – śledzi twarz kamerą i wysyła docelowe kąty (`L pan tilt ms`) maksymalnie 10 razy na sekundę. Model językowy może zlecić gest (`G nod`).
2. **ESP32 decyduje, *jak* się poruszyć** – wygładza śledzenie do celu mechanizmem sprężyny, obsługuje klatki gestów i dodaje mikro-ruchy w spoczynku.
3. **Serwa wykonują ruch** – sygnał PWM 50 Hz, 500–2500 µs.

Dzięki temu podziałowi ruch jest płynny nawet przy chwilowych opóźnieniach Bluetooth, a gesty działają też bez telefonu (np. z konsoli `tools/ble_console.py`).

## Śledzenie twarzy (pętla sprzężenia zwrotnego)

Kamera porusza się z głową. `HeadController` dodaje odchyłkę w kadrze do bieżącej pozy z firmware i wyznacza bezwzględny cel, zamiast sumować kolejne poprawki:

```
cel_pan = bieżący_pan + odchyłka_kątowa_twarzy_w_kadrze
```

- **Histereza**: małe przesunięcia obsługują oczy; PAN zaczyna ruch przy odchyłce 9° (13° dla odległej twarzy), TILT przy 7° (10° dla odległej).
- **Pauza po geście** 1,8 s – śledzenie nie przerywa kiwnięcia głową.
- Pole widzenia kamery bierzemy z profilu telefonu (`DeviceProfile.kt`).
- Jeśli głowa **ucieka** od twarzy zamiast za nią podążać – ustaw `invertPan` / `invertTilt` w profilu telefonu albo `PAN_INVERT` w firmware.
- Przy oscylacji sprawdź ustawienie osi, raport `A pan tilt`, pole widzenia i progi w `HeadController.kt`. Firmware raportuje pozycję zadaną serwom, nie pomiar fizycznego kąta.

## Komendy

Pełna specyfikacja: [protokol-ble.md](protokol-ble.md). Najważniejsze:

| Komenda | Działanie |
|---|---|
| `L 20 -5 300` | spójrz 20° w prawo, 5° w dół; 300 ms to orientacyjny czas dojścia |
| `G nod` / `G shake` | tak / nie |
| `G happy` `G sad` `G curious` | gesty emocji |
| `G sleep` / `G wake` | zaśnij (głowa opada) / obudź się |
| `H` | wróć do środka |
| `I 0` / `I 1` | wyłącz / włącz mikro-ruchy w spoczynku |

## Kalibracja krok po kroku

1. Zamontuj serwa **bez** telefonu, wgraj firmware, otwórz monitor portu (`pio device monitor`).
2. Wpisz `H`. Odkręć ramię serwa i załóż je tak, żeby płytka patrzyła prosto przed siebie i była pionowa.
3. Dostrój `PAN_CENTER_US` / `TILT_CENTER_US` w `firmware/include/config.h` (kroki po ~10 µs).
4. Sprawdź kierunki: `L 30 0` powinno obrócić głowę w **prawo robota** (Twoje lewo, gdy patrzysz na niego). `L 0 20` – w górę. W razie potrzeby ustaw `*_INVERT`.
5. Przypnij **najcięższy** telefon (Fold8 Ultra rozłożony) i przejdź po krańcach (`L -80 0`, `L 80 0`, `L 0 -25`, `L 0 30`). Zawęź `PAN_MIN/MAX`, `TILT_MIN/MAX`, jeśli coś zahacza albo serwo się męczy.
6. W aplikacji te same granice są w `Config.kt` – utrzymuj je zgodne.

## Dobór serw i obciążenie

Najtrudniej ma oś **TILT**: telefon jest wysunięty przed oś obrotu, więc serwo musi utrzymać moment siły.

| Konfiguracja | Masa na głowie* | Zalecane serwo TILT |
|---|---|---|
| S23 (≈168 g) | ≈ 270 g | MG90S wystarczy, lepiej MG996R / DS3218 |
| Flip6 (≈187 g) | ≈ 290 g | MG996R / DS3218 |
| Fold8 Ultra rozłożony (≈215 g, szeroki) | ≈ 320 g | **MG996R / DS3218 lub mocniejsze** |

\* Wartości w tabeli są wstępnymi szacunkami, nie pomiarami gotowego kasku. Sam Anker waży ok. 67 g. Przed doborem serwa zważ całą ruchomą głowę z uchwytem, ładowarką, telefonem i etui oraz sprawdź środek ciężkości.

Zasady, które robią największą różnicę:

- **Oś TILT jak najbliżej środka ciężkości telefonu** – wtedy nawet małe serwo daje radę i ruch jest cichszy.
- **Oś PAN na łożysku** (np. łożysko „lazy susan” Ø 60–100 mm) – ciężar trzyma łożysko, serwo tylko obraca.
- Serwa cyfrowe z metalowymi zębatkami są mniej podatne na luzy; dla najcichszej pracy rozważ później silniki gimbalowe z SimpleFOC (patrz roadmapa).
- Serwa zasilaj z osobnej przetwornicy 5–6 V / min. 3 A (MG996R pobiera chwilowo do ~2 A).

## Bezpieczeństwo

- Ruch głowy jest ograniczany programowo w dwóch miejscach (aplikacja i firmware) – nie usuwaj limitów z `config.h`.
- Po rozłączeniu telefonu ESP32 wraca do środka.
- Przy montażu i kalibracji trzymaj palce z dala od jarzma.
