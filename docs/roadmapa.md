# Roadmapa

Stan: `main` (`f5b8b0c`), [build 86](https://github.com/arekp/deskmate-diy/releases/tag/build-86). Szczegóły i kryteria odbioru: [Alfred / Orbit](./alfred-orbit.md).

## Jest w aplikacji

- Podstawy: śledzenie twarzy i sceny, oczy i gesty, BLE PAN/TILT, ustawienia, kopia konfiguracji, diagnostyka, Gemini Live, VAD, słowo budzące i przerywanie wypowiedzi.
- Narzędzia pogody, wyszukiwania, opisu sceny/OCR i ekranu PC. Home Assistant można podłączyć jako skonfigurowany serwer MCP.
- A1–A4: tryb prywatności, szyfrowana pamięć z opcjonalnym dziennikiem, timery i przypomnienia, kontrola wykonania narzędzi.
- B1–B5: kalendarz Androida, muzyka i radio, powitania jednej osoby z własnym modelem, lokalne inicjatywy i tryb stacjonarny. To nie jest pełny kiosk ani system Pomodoro: przełącznik „Skupienie” wycisza inicjatywy z pamięci.

## Do odbioru na urządzeniach

- [ ] S23 Ultra SM-S918B: zwolnienie czujników w prywatności, restart, alarmy z ograniczeniami Androida, aktualizacja bez utraty danych, radio, autostart oraz przełączenie Live → tryb zwykły.
- [ ] Kalibracja rozpoznawania osoby dla wybranego modelu TFLite i test błędnych dopasowań.
- [ ] Profile i uchwyty: pomiary S23 Ultra w etui i osobny profil CAD; weryfikacja Fold8 Ultra (kod, kamery po złożeniu i rozłożeniu) oraz Flip6.

## Ujednolicenie Alfreda – przed nowymi integracjami

Zakres i przypadki odbioru: [specyfikacja spójności Alfreda](./spojnosc-alfreda.md). To plan zmian, nie funkcje bieżącego wydania.

- [ ] P0: wspólny kontekst i kontrola zapisów, następnie kontynuacja przerwanej rozmowy bez powtarzania operacji.
- [ ] P1: zakres ustawień AI, zgodność modeli z zadaniem, wspólny katalog narzędzi, instrukcje i pomiar użycia.

## Dalsze prace

- Android: Orbit Desk, Gmail i Slack, ekran zewnętrzny Flip6, Pomodoro, schowek PC ↔ robot i lokalne modele mowy/LLM.
- Firmware: negocjacja rozszerzeń BLE, aktualizacja OTA przez Bluetooth i opcjonalna oś ROLL.
- Sprzęt: wymienne uchwyty, cichszy napęd i opcjonalny hub USB.
- Koncepcje na później: wykonywanie skilli Markdown i klient iOS.
