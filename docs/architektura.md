# Architektura DeskMate DIY

Stan kodu: `main`, `f5b8b0c` ([build 86](https://github.com/arekp/deskmate-diy/releases/tag/build-86)). Instrukcja obsługi i pliki źródłowe: [aplikacja Android](./aplikacja-android.md). Kryteria odbioru i dalsze prace: [Alfred / Orbit](./alfred-orbit.md).

```mermaid
flowchart LR
    CAM[Kamera] --> FT[CameraX + ML Kit]
    FT --> B[DeskMateBrain]
    FT --> P[Lokalne powitanie jednej osoby]
    FT --> H[HeadController]
    MIC[Mikrofon] --> EAR[AmbientEar: VAD i słowo budzące]
    EAR --> B
    B --> LIVE[Gemini Live: audio przez WebSocket]
    B --> STT[Android SpeechRecognizer]
    STT --> A[Assistant: historia i rundy narzędzi]
    A --> R[LlmRouter: Gemini / OpenRouter / Claude]
    A --> TTS[Android TextToSpeech]
    LIVE --> AUDIO[AudioTrack]
    B --> E[EyesScreen: emocje i napisy]
    LIVE --> G[Kontrola dostępu ToolGate]
    A --> G
    G --> L[Pamięć, agenda, odtwarzacz]
    G --> N[Pogoda, wyszukiwanie, opis sceny, ekran PC, MCP]
    B --> BLE[RobotLink: BLE GATT]
    H --> BLE
    BLE --> F[ESP32: Motion, PAN i TILT]
    F -->|TOUCH / A pan tilt| BLE
```

## Granice modułów

- **Telefon steruje zachowaniem.** `MainActivity` obsługuje interfejs i uprawnienia, a `DeskMateBrain` łączy zdarzenia kamery, mikrofonu, dotyku i BLE. `HeadController` wylicza cel z położenia twarzy i ostatniej pozy zgłoszonej przez firmware. ESP32 wykonuje komendy PAN/TILT i gesty; nie wykonuje rozpoznawania ani zapytań do AI. Szczegóły: [protokół BLE](./protokol-ble.md).
- **Dwie ścieżki głosowe.** Live przesyła PCM do Gemini i odbiera głos oraz transkrypcje. Tryb zwykły rozpoznaje wypowiedź usługą Androida i wysyła tekst przez `LlmRouter`; odpowiedź odczytuje Android TTS. Przy niedostępnym Live aplikacja może przejść do trybu zwykłego. Kontekst routera i uchwyt wznowienia Live są oddzielne; nie są trwałym dziennikiem.
- **Narzędzia.** Obie ścieżki dostają narzędzia wbudowane i, zależnie od trybu, narzędzia MCP. `ToolGate` sprawdza blokadę przed wywołaniem i pamięta w RAM pomyślne wyniki wybranych identycznych zapisów w tej samej turze. Moduły osobno sprawdzają uprawnienia, profil i zgody. `express` i `end_conversation` są obsługiwane wewnątrz Live. Nie ma ogólnego mechanizmu zatwierdzania wszystkich akcji MCP.
- **Dane i chmura.** Klatki kamery są analizowane lokalnie. Do modelu mogą trafić opis sceny lub wynik OCR, zrzut z pomocnika PC oraz wyniki narzędzi. Dane z pamięci i agendy mają dodatkowe ograniczenia zgód. Gemini Live wysyła także nagranie zebrane tuż przed połączeniem, jeśli jest dostępne. Systemowe STT i TTS zależą od wybranej usługi.
- **Prywatność.** Przełącznik aplikacji blokuje uruchamianie czujników, kończy sesję, zleca zwolnienie zasobów i pozostawia lokalny panel pamięci oraz alarmy. Nie jest to globalna blokada systemowa; moment zwolnienia mikrofonu i kamery trzeba sprawdzić na telefonie.

[Koncepcja rozbudowy agenta](./agent-architektura.md) obejmuje też elementy, których jeszcze nie ma: wspólną kolejkę zdarzeń, uruchamianie skilli Markdown i centralne zatwierdzanie akcji.
