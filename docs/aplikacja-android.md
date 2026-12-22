# Oprogramowanie telefonu (aplikacja Android) – jak działa i jak je rozwijać

## Asystent – pierwsze uruchomienie A1–B5

Bez klucza AI dotknij ekranu i powiedz „Co potrafisz?”. Spróbuj „Która godzina?”, „Jaka jest pogoda?”, „Ustaw minutnik na pięć minut”, „Przypomnij mi za 10 minut o herbacie”, „Zanotuj kupić chleb”, „Włącz radio”. Minutniki, przypomnienia i notatki wymagają odblokowanego telefonu i profilu właściciela w **Pamięć i zwyczaje**. Zezwól na powiadomienia, wpisz miasto w ustawieniach pogody, dodaj stację lub pliki muzyczne w **Muzyka i start**.

W trybie zwykłym te polecenia nie wymagają modelu językowego. Pogoda i radio potrzebują internetu, a rozpoznawanie mowy zależy od wybranej usługi Androida. Jeśli skonfigurujesz Gemini Live, głos domyślnie trafia do Gemini. Aby pozostać w trybie zwykłym, wyłącz rozmowę na żywo w **Mowa**.

Na ekranie oczu wybierz **Asystent**. Długie przytrzymanie otwiera ustawienia. **Prywatność** zamyka rozmowę, zatrzymuje odtwarzanie i blokuje ponowne uruchomienie kamery i mikrofonu także po restarcie, jeśli zapis ustawienia się powiódł. Wyłącz ją ręcznie. W tym trybie nadal można otworzyć lokalną pamięć i alarmy.

1. **Pamięć i zwyczaje:** na odblokowanym telefonie włącz profil właściciela. Gość nie ma dostępu do pamięci ani agendy. Profil jest wyborem na ekranie, nie osobnym uwierzytelnieniem. Możesz dodać fakty, notatki, hobby i rocznice. Dziennik (30 dni), inicjatywy i przekazywanie wyników modelowi wymagają osobnych zgód. Rozmowa z modelem w chmurze nie jest lokalna. Inicjatywy mogą odczytać treść notatki na głos.
2. **Alarmy i kalendarz:** włącz powiadomienia. Bez specjalnego dostępu do dokładnych alarmów czas dostarczenia jest przybliżony. Zaznacz kalendarze dostępne na telefonie (również zsynchronizowane z Google). Głosowa obsługa agendy wymaga zgody na dane w chmurze.
3. **Muzyka i start:** wybierz pliki audio lub zapisz adres HTTPS strumienia. Podczas odtwarzania użyj dotyku zamiast słowa budzącego. Przejście w tło zatrzymuje odtwarzanie. Zwykły telefon po rozruchu może wymagać otwarcia powiadomienia; nie jest to instalacja w trybie kiosku.
4. **Osoby → Pobierz i wczytaj** – opcjonalne powitanie po imieniu. Alfred pobierze MobileFaceNet (5 MB) i sprawdzi sumę SHA-256 przed wczytaniem. Możesz też [pobrać model ręcznie](https://raw.githubusercontent.com/estebanuri/face_recognition/dbf9732725cf1ab6e06b412651bb4858b5dfe0df/android/app/src/main/assets/mobile_face_net.tflite) i użyć **Wybierz plik z telefonu → Pobrane**. Wpisz imię, potwierdź zgodę i spójrz w kamerę na trzy ujęcia. Rozpoznawanie działa na telefonie, nie odblokowuje pamięci. Wzorzec usuniesz w tej samej zakładce. Do zwykłego wykrywania twarzy i rozmowy ten plik nie jest potrzebny.

Poniższy opis dotyczy `main` (`f5b8b0c`). Kryteria odbioru: [Alfred – zakres Orbit](./alfred-orbit.md).

Aplikacja **DeskMate DIY** zamienia telefon w „mózg” i „twarz” robota. Kod: `android/app/src/main/java/pl/arekp/deskmate/`. Język: Kotlin, interfejs: Jetpack Compose, minimalny Android 8.0 (API 26).

## 1. Z czym się łączy

```
                    ┌──────────────────────────────────────────┐
                    │           TELEFON – DeskMate DIY          │
                    │                                           │
  Kamera przednia ─►│ FaceTracker (ML Kit, lokalnie)            │
  Mikrofon ────────►│ Speech: SpeechRecognizer ─┐               │
  Głośnik ◄─────────│ Speech: TextToSpeech      │               │
  Ekran ◄───────────│ EyesScreen (oczy)         ▼               │
                    │                     DeskMateBrain          │
                    │                        │       │           │
                    └────────────────────────┼───────┼───────────┘
                                             │       │
             Bluetooth LE (GATT, tekst) ◄────┘       └────► HTTPS
                       │                                     │
            ┌──────────▼─────────┐            ┌──────────────▼──────────────┐
            │ ESP32 – ciało       │            │ LlmRouter – wybiera model:  │
            │ serwa, dotyk        │            │  Gemini API (darmowy)       │
            └────────────────────┘            │  OpenRouter (darmowe modele)│
                                             │  Claude API (płatny)        │
                                             └─────────────────────────────┘
                                             ┌─────────────────────────────┐
              HTTP w sieci lokalnej (opcja) ─►│ PC: desktop/screen_helper.py│
                                             │ zrzut ekranu na żądanie      │
                                             └─────────────────────────────┘
```

| Połączenie | Protokół | Co płynie | Kiedy |
|---|---|---|---|
| **Robot (ESP32)** | Bluetooth LE, usługa `4d7d0001-…` | komendy tekstowe `L`/`G`/`H` → robot; zdarzenia `TOUCH`, `OK` ← robot | stale, gdy robot jest w zasięgu ([protokol-ble.md](protokol-ble.md)) |
| **Modele AI (przez router)** | HTTPS → Gemini API (`generativelanguage.googleapis.com`), OpenRouter (`openrouter.ai`), Claude (`api.anthropic.com`) | tekst rozmowy, definicje narzędzi; opcjonalnie zrzut ekranu | po każdej wypowiedzi użytkownika |
| **Rozmowa na żywo (domyślnie)** | WebSocket → Gemini Live API (`BidiGenerateContent`), nagłówek `x-goog-api-key` | mikrofon PCM 16 kHz ↑, głos PCM 24 kHz ↓, napisy obu stron, wywołania narzędzi | od słowa budzącego / dotyku / głosu do końca rozmowy (cisza ~12 s, pożegnanie, dotyk) |
| **Słowo budzące** | w telefonie (openWakeWord TFLite z Usług Google Play + własny klasyfikator) | detekcja jest lokalna; bufor z początku wypowiedzi może trafić do Live po połączeniu | w spoczynku, także podczas snu, gdy opcja jest włączona; nie w prywatności ani podczas odtwarzania |
| **Rozpoznawanie mowy** (tryb zwykły / zapas) | systemowa usługa Androida (`SpeechRecognizer`) | dźwięk z mikrofonu → tekst; zwykle przetwarzany przez usługę Google/Samsung, często w chmurze | gdy robot „słucha” |
| **Synteza mowy** | systemowy `TextToSpeech` (głos pl-PL) | tekst → dźwięk | gdy robot odpowiada |
| **Pomocnik ekranu PC** (opcja) | HTTP w LAN, nagłówek `X-Token` | JPEG ze zrzutem ekranu | przy wywołaniu `look_at_screen`; prompt zaleca użycie na prośbę użytkownika |
| **Kamera** | CameraX + ML Kit | klatki nie opuszczają telefonu; pozycja służy do śledzenia, a opis sceny lub OCR może trafić do modelu | gdy kamera jest aktywna; OCR na żądanie |

Uprawnienia: `CAMERA`, `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS` (głośnik w trybie rozmowy – wycinanie echa w Live), `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT` (Android 12+) / `ACCESS_FINE_LOCATION` (Android 8–11), `INTERNET`.
Agenda i tryb stacjonarny używają także `READ_CALENDAR`, `POST_NOTIFICATIONS` (Android 13+), `SCHEDULE_EXACT_ALARM` (specjalny dostęp od Androida 12) i `RECEIVE_BOOT_COMPLETED`.

## 2. Moduły

| Moduł (plik) | Odpowiedzialność | Główne zależności |
|---|---|---|
| `MainActivity.kt` | start, pełny ekran, ekran nie gaśnie, prośba o uprawnienia, przytrzymanie palca → ustawienia | Compose, `DeskMateBrain` |
| `DeskMateBrain.kt` | **orkiestrator zachowań** – łączy wszystkie moduły, prowadzi rozmowę, sen/pobudka, emocje, gesty | wszystkie poniższe |
| `Settings.kt` | tryb routera, klucze i modele Gemini / OpenRouter / Claude, pomocnik ekranu (SharedPreferences, z zapasem z `local.properties`) | – |
| `Config.kt` | stałe: UUID BLE, limity ruchu, czułość śledzenia, czasy, prompt systemowy | – |
| `DeviceProfile.kt` | profile S23, S23 Ultra, Fold8 Ultra, Flip6 i GENERIC; niezależne od wymiarów uchwytu | `Build.MODEL` |
| `ble/RobotLink.kt` | skanowanie po UUID, połączenie GATT, kolejka zapisów (jeden naraz), powiadomienia, auto-reconnect co 3 s | Android Bluetooth LE |
| `vision/FaceTracker.kt` | kamera przednia → ML Kit (lokalnie): `FaceObservation` (pozycja −1…1, rozmiar, uśmiech, orientacja głowy) dla analizowanych klatek, etykiety sceny nie częściej niż co 3 s, poza co 250 ms, `waves` (machanie), `readText()` (OCR na żądanie) | CameraX, ML Kit |
| `vision/WaveDetector.kt` | machanie i podniesiona ręka z punktów pozy (nadgarstek nad barkiem + ≥ 3 zmiany kierunku w 1,8 s) | – |
| `vision/LabelsPl.kt` | polskie nazwy częstych etykiet ML Kit | – |
| `mcp/McpClient.kt` | lekki klient MCP (Streamable HTTP, JSON-RPC): initialize, tools/list, tools/call; odpowiedzi JSON i SSE, sesja `Mcp-Session-Id` z ponownym łączeniem | OkHttp |
| `mcp/McpServers.kt` | konfiguracja serwerów (ustawienia, import `mcpServers`), `McpSchema` (schematy pod Gemini, nazwy `ha__…`), `McpTool`, `McpManager` (łączenie w tle, narzędzia dla agenta) | – |
| `ai/WeatherTool.kt` | `get_weather`: pogoda i prognoza z Open-Meteo (bez klucza), miasto domyślne z ustawień | OkHttp |
| `ai/WebSearchTool.kt` | `web_search`: Google przez Gemini (grounding, klucz Gemini), bez klucza / przy błędzie – Wikipedia | OkHttp |
| `ai/LookTool.kt` | narzędzie `look_around` dla modelu: opis kadru tekstem (twarz, etykiety, ręka, OCR) – obraz nie wychodzi z telefonu | – |
| `vision/HeadController.kt` | kierunek twarzy **w pokoju** (bieżąca poza zgłoszona przez firmware w `A pan tilt` + odchyłka w kadrze), histereza, małe przesunięcia tylko oczami, szukanie po zgubieniu; komendy `L pan tilt ms` | `DeviceProfile`, `Config` |
| `voice/live/LiveSession.kt` | **rozmowa na żywo** (Gemini Live): połączenie z zapasowymi modelami, wznowienie kontekstu (uchwyt sesji, 10 min), narzędzia w trakcie mówienia (`express` w tle), `end_conversation`, koniec po ciszy | OkHttp WebSocket |
| `voice/live/LiveProtocol.kt` | wiadomości Live API (setup, audio, toolResponse, odczyt zdarzeń) – czysty JSON, testy w `LiveProtocolTest` | org.json |
| `voice/live/LiveAudio.kt` | mikrofon 16 kHz (AEC, NS) i głośnik 24 kHz w trybie rozmowy (MODE_IN_COMMUNICATION) – da się przerwać robotowi | AudioRecord, AudioTrack |
| `voice/AmbientEar.kt` | nasłuch w spoczynku – jeden mikrofon: głośność (zaczynasz mówić, patrząc na robota), słowo budzące, zapis od sygnału do połączenia z Live | `BargeInVad`, `WakeWordDetector` |
| `voice/wake/WakeWordDetector.kt`, `WakeModel.kt` | słowo budzące „Alfred” / „Alfredzie”: melspektrogram + odciski openWakeWord (TFLite z Usług Google Play), klasyfikator w czystym Kotlinie; modele w `assets/wake` z treningu `tools/wakeword` | play-services-tflite |
| `voice/Speech.kt` | `listenOnce()` – jedna wypowiedź → tekst; `say()` – mówi i czeka na koniec | SpeechRecognizer, TextToSpeech |
| `ai/Assistant.kt` | rozmowa: historia (20 wiadomości) we wspólnym formacie, **pętla narzędzi** (do 4 rund), wycofanie tury po błędzie | `LlmRouter` |
| `ai/llm/LlmRouter.kt` | **router modeli**: kolejność wg trybu, automatyczne przełączanie przy limitach i błędach, „ławka kar” | dostawcy |
| `ai/llm/GeminiProvider.kt`, `OpenRouterProvider.kt`, `ClaudeProvider.kt` | tłumaczenie wspólnego formatu na API danego dostawcy i z powrotem | OkHttp, org.json |
| `ai/llm/Model.kt` | wspólny format: wiadomości, tekst, obrazy, wywołania i wyniki narzędzi, klasy błędów | – |
| `ai/AssistantTool.kt` | interfejs narzędzia + pomocniki do schematów JSON | – |
| `ai/Tools.kt` | `look_at_screen`; `ExpressTool` definiuje `express` dla Live, a tryb zwykły czyta znacznik miny i gestu. Czas jest w promptach. | `Settings`, OkHttp |
| `ai/ExpressionTag.kt` | odczyt miny i gestu ze znacznika na początku odpowiedzi, np. `[happy nod]` | – |
| `voice/ListenPolicy.kt` | kiedy słuchać: dotyk, słowo budzące, przerwanie, jedno dopytanie, głos przy spojrzeniu | – |
| `voice/BargeInMic.kt`, `voice/BargeInVad.kt` | lekki nasłuch głośności: przerywanie robota i wykrycie, że zaczynasz mówić | – |
| `ui/EyesScreen.kt` | rysowanie twarzy na Canvas: oczy (powieki, asymetria, blask, kolor), usta poruszające się w rytm sylab mówionych przez TTS, dodatki (rumieńce, serca, „Zzz”, kropki myślenia, „?”, iskierki), mruganie, sakkady, kropka „słucham”, napisy | Compose |
| `ui/FaceStyle.kt` | parametry twarzy dla każdej emocji (same liczby – łatwo stroić i testować) | – |
| `ui/Emotion.kt` | 12 emocji: neutral, happy, sad, curious, thinking, sleepy, surprised, listening, excited, love, confused, angry | – |
| `ui/Ticker.kt` | **pasek informacji** na dole ekranu (styl wiadomości TV): czynność, co zrozumiał, model, tryb, zdarzenia | – |
| `ui/SettingsScreen.kt` | pełnoekranowe ustawienia (przytrzymanie palca na oczach): sekcje w kartach, skróty, szkic z „Zapisz” i pytaniem o niezapisane zmiany; na czas ustawień robot wstrzymany (`DeskMateBrain.pause/resume`) | Compose |
| `ConfigBackup.kt` | kopia całej konfiguracji do pliku JSON i odczyt (eksport/import w ustawieniach); `Settings.CONFIG_VERSION` + `migrate()` – zasady zgodności dla kolejnych wersji | – |

### Implementacja funkcji asystenta

| Funkcja | Kod i przepływ |
|---|---|
| Prywatność | [`Privacy`](../android/app/src/main/java/pl/arekp/deskmate/Privacy.kt) zapisuje flagę w `sensor_policy` niezależnie od kopii ustawień. `MainActivity` zatrzymuje odtwarzacz i `DeskMateBrain`; anulowany jest zakres korutyn, kamera jest odpinana od CameraX, a nasłuch otrzymuje sygnał zatrzymania. Komunikat oznacza blokadę, nie potwierdzenie zwolnienia każdego zasobu. |
| Pamięć i dziennik | [`Memory`](../android/app/src/main/java/pl/arekp/deskmate/personal/Memory.kt) i [`Vault`](../android/app/src/main/java/pl/arekp/deskmate/personal/Vault.kt) zapisują rekordy w SQLite (`noBackupFilesDir/personal.db`), z AES-GCM i kluczem w Android Keystore. Dziennik jest domyślnie wyłączony; wygasłe rekordy są usuwane w transakcjach dostępu. „Zapomnij wszystko” usuwa też hobby, rocznice i zgody oraz czyści lokalny kontekst rozmowy, nie alarmy ani dane u dostawców. |
| Timery i przypomnienia | [`AgendaReceiver`](../android/app/src/main/java/pl/arekp/deskmate/schedule/AgendaReceiver.kt) synchronizuje `AlarmManager` z atomowo zapisywanym JSON-em (`noBackupFilesDir/agenda-owner-v1.json`, bez dodatkowego szyfrowania). Timery używają zegara monotonicznego w ramach jednego rozruchu i terminu UTC po restarcie; przypomnienia kalendarzowe mają termin UTC wyznaczony z podanej daty i strefy. Powiadomienie podaje liczbę zdarzeń, bez etykiet. |
| Kalendarz | [`Meetings`](../android/app/src/main/java/pl/arekp/deskmate/schedule/Meetings.kt) odczytuje wystąpienia z `CalendarContract` w wybranych kalendarzach. Alarm przed spotkaniem jest aktualizowany podczas synchronizacji agendy. `calendar_add` otwiera formularz systemowy, bez cichego zapisu i bez osobnego API Google. |
| Narzędzia Live i routera | [`ToolGate`](../android/app/src/main/java/pl/arekp/deskmate/ai/ToolGate.kt) sprawdza aktywność tury i dostępność funkcji. W tej samej turze powtórzenie zapisu z tymi samymi argumentami korzysta z poprzedniego wyniku. Pamięć i agenda zapisują potwierdzenia według ID operacji. Nowa wypowiedź po restarcie jest nową operacją. |
| Muzyka i radio | [`PlayerDesk`](../android/app/src/main/java/pl/arekp/deskmate/media/PlayerDesk.kt) odtwarza w Media3 pliki wybrane przez systemowy selektor i zapisane stacje HTTPS. Obsługuje przyciszanie przy rozmowie oraz narzędzie `media_control`; wyjście w tło zatrzymuje odtwarzanie. |
| Powitania po imieniu | [`People`](../android/app/src/main/java/pl/arekp/deskmate/people/People.kt) pobiera trzy próbki i zapisuje jeden zaszyfrowany wzorzec z identyfikatorem modelu. Rozpoznawanie odbywa się lokalnie na klatkach z jedną twarzą; powitanie wymaga kolejnych zgodnych dopasowań. Importowany model nie wchodzi do APK. |
| Hobby, rocznice i wspomnienia | [`Entries`](../android/app/src/main/java/pl/arekp/deskmate/personal/Entries.kt) wybiera podpowiedź z zapisanych wpisów, z uwzględnieniem zgody, ciszy, skupienia i limitu dziennego. `DeskMateBrain` sprawdza możliwość odezwania się co minutę, gdy użytkownik patrzy na robota i nie trwa rozmowa ani odtwarzanie. |
| Tryb stacjonarny | [`DeskReceiver`](../android/app/src/main/java/pl/arekp/deskmate/media/DeskReceiver.kt) obsługuje start systemu i dokowanie, a `PlayerDesk` odbiera podłączenie zasilania za życia instancji aplikacji. Na zwykłym urządzeniu w tle pokazuje powiadomienie, jeśli jest dozwolone. Wznowienie zapisanej stacji wymaga osobnej zgody i widocznej aplikacji. |

## 3. Jak działa – przepływ

### 3.1 Start
1. `MainActivity` prosi o uprawnienia → `DeskMateBrain.start()`.
2. Uruchamiają się: synteza i rozpoznawanie mowy, skanowanie BLE, kamera.
3. Po połączeniu z robotem aplikacja wysyła `G wake` (robot „budzi się”).

### 3.2 Pętle działające równolegle (korutyny)

```
faces.collect      ─► onFace(): śledzenie głową + kierunek oczu + wybudzenie
robot.events       ─► "TOUCH" → radość
robot.state        ─► napis statusu (profil telefonu · stan robota)
conversationLoop() ─► rozmowa (niżej)
sleepWatcher()     ─► 60 s bez twarzy → G sleep + oczy SLEEPY
```

### 3.3a Rozmowa na żywo (Gemini Live, domyślnie)

```
 [czeka] – nasłuch w telefonie: słowo budzące „Alfred” / „Alfredzie” (zawsze, też we śnie) + głośność, gdy patrzysz na robota
    │  sygnał: słowo budzące · dotknięcie · zaczynasz mówić, patrząc na robota
    ▼  (łączenie ~1 s – mikrofon nasłuchu zbiera, co mówisz; trafia do Gemini zaraz po połączeniu)
 [ROZMOWA] jeden WebSocket: mikrofon płynie na bieżąco, głos wraca od razu (usta w rytm głośności)
    │   • przerywasz głosem → robot milknie (serwer: „interrupted”; telefon wycina echo w trybie rozmowy)
    │   • model sam woła narzędzia: express (mina + gest, w tle), pogoda, wyszukiwarka, kamera, ekran PC, Home Assistant
    │   • napisy: co usłyszał / co mówi
    ▼  koniec: ~12 s ciszy · pożegnanie (narzędzie end_conversation) · dotknięcie · ustawienia
 [czeka] – kolejna rozmowa w ciągu 10 min pamięta poprzednią (wznowienie sesji)
```

Gdy brakuje klucza lub Gemini jest wyłączone, robot wybiera tryb zwykły. Po błędzie połączenia wstrzymuje kolejne próby Live na 3 minuty. Jeśli nie można wznowić rozpoczętej sesji, do trybu zwykłego trafia tylko wypowiedź z końcowym znacznikiem transkrypcji, bez rozpoczętego zapisu. Fragment wymaga powtórzenia. Po rozpoczęciu zapisu aplikacja podaje stan zamiast ponownie zlecać działanie.

Oba tryby współdzielą w RAM zakończone pary wypowiedzi. Nowa sesja Live bez uchwytu dostaje tekst, bez obrazów i wywołań narzędzi. Po 10 minutach bezczynności przy następnym wybudzeniu kontekst jest usuwany. Zapis ustawień, prywatność i „Zapomnij wszystko” również go czyszczą. Dziennik nie jest źródłem kontekstu.

Oba tryby widzą ten sam katalog funkcji wbudowanych i podłączonych serwerów MCP. Powtarzające się nazwy są pomijane. Każde wywołanie MCP oraz udostępnienie ekranu PC wymaga potwierdzenia na telefonie (30 sekund). Bez adresu pomocnika funkcja ekranu jest niedostępna.

### 3.3b Rozmowa w trybie zwykłym (rozpoznawanie mowy → router → synteza)

```
 [czeka] – AmbientEar ocenia głośność i opcjonalnie wykrywa słowo budzące
    │  start słuchania (ListenPolicy) – jeden z sygnałów:
    │   • zaczynasz mówić, patrząc na robota     • dotknięcie ekranu
    │   • przerwałeś robota                      • RAZ zaraz po odpowiedzi (dopytanie, 6 s)
    ▼
 [SŁUCHA] – oczy LISTENING, słowa pojawiają się na ekranie na bieżąco, limit 15 s
    │ cisza → wraca do [czeka] i NIE słucha ponownie bez nowego sygnału
    ▼ koniec wypowiedzi → od razu oczy THINKING
 polecenia lokalne (bez AI, od razu): stop / cisza · tryb debug · która godzina · jaki dziś dzień
    ▼ inne pytania
 [MYŚLI] Assistant.ask() → LlmRouter – zwykle JEDNO zapytanie:
    │   prompt zawiera datę i godzinę; model zaczyna odpowiedź od znacznika „[mina gest]”
    │   narzędzia tylko gdy trzeba: look_around (kamera), look_at_screen (PC)
    ▼
 [MÓWI] TTS + usta + mina/gest ze znacznika; da się przerwać (dotyk, ręka, głos)
```

Mina i gest: model pisze np. `[happy nod] Jasne!`. `Expression.parse()` usuwa znacznik z tekstu do czytania, aplikacja zmienia oczy i wysyła do robota `G nod` (śledzenie twarzy wstrzymuje się na 1,8 s, żeby nie przerwać gestu). Wcześniej służyło do tego narzędzie `express`, co dawało drugie zapytanie do AI przy prawie każdej odpowiedzi.

**Szybkość odpowiedzi (router):** Gemini z niskim poziomem myślenia (`thinkingLevel: low`, dla 2.5 `thinkingBudget: 0`; jeśli model odrzuci ustawienie, ponowienie bez niego), limit 15 s na zapytanie z prawdziwym anulowaniem, a gdy model nie odpowie w 5 s, router pyta równolegle następny **darmowy** model i bierze pierwszą odpowiedź (płatnego Claude nie uruchamia „na zapas”).

### 3.4 Śledzenie twarzy

Kamera jest w telefonie i obraca się razem z głową, więc to pętla sprzężenia zwrotnego. Od wersji z „ruchem jak pies”
aplikacja liczy kierunek twarzy w pokoju z pozy zadawanej serwom (firmware zgłasza `A pan tilt`, także w trakcie
gestów; brak pomiaru fizycznego kąta). Cel głowy jest bezwzględny (bez sumowania poprawek), a głowa rusza przy odchyłce > 9° (daleko 13°) –
mniejsze załatwiają oczy. Firmware prowadzi ruch sprężyną (35% drogi co 20 ms, 15–220°/s). Szczegóły i strojenie: [sterowanie-mocowaniem.md](sterowanie-mocowaniem.md).

### 3.4a Przerywanie robota

Nie trzeba czekać, aż robot skończy mówić. Przerywasz go:
- **dotknięciem ekranu** (krótkie; przytrzymanie dalej otwiera ustawienia) – działa zawsze, także żeby zacząć mówić bez patrzenia w kamerę,
- **machaniem** wykrytym z pozy ML Kit (tryb zwykły; sama podniesiona ręka opisuje scenę),
- **głosem** (ustawienia → Przerywanie robota, domyślnie włączone, eksperymentalne): podczas mówienia `voice/BargeInMic.kt` nasłuchuje mikrofonu (źródło VOICE_COMMUNICATION z systemowym wycinaniem echa), a `voice/BargeInVad.kt` uznaje mowę, gdy poziom jest ≥ 9 dB nad echem głosu robota przez większość 300 ms. Dźwięk nie jest zapisywany – liczy się tylko głośność.

Po przerwaniu robot milknie i od razu słucha; model dostaje dopisek „(Przerwałem Ci poprzednią odpowiedź.)”. Słowa „stop / cisza / przestań / wystarczy” tylko uciszają robota, bez pytania modelu. W trybie debug pasek pokazuje „Przerywanie: mikrofon … dB, próg … dB, AEC tak/nie” – po tym widać, czy echo nie jest za głośne. Pierwsze sylaby przerywającego zdania mogą umknąć (mikrofon przełącza się z nasłuchu na rozpoznawanie ~0,3 s), więc najlepiej zacząć od „poczekaj…” albo powtórzyć pytanie.

### 3.5 Pasek informacji (na dole ekranu)

Jak w wiadomościach TV: czerwony blok z bieżącą czynnością – **CZEKAM / SŁUCHAM / MYŚLĘ / MÓWIĘ / ŚPIĘ** – a obok przesuwający się tekst:

`ROZUMIEM: „…”  ◆  MODEL: Gemini (gemini-flash-latest)  ◆  TRYB: Automatycznie  ◆  ROBOT: POŁĄCZONY  ◆  20:41 Gest: kiwam głową  ◆  20:40 Gemini: limit zapytań – próbuję dalej`

Zdarzenia (5 ostatnich, z godziną): zmiana modelu, przełączenie routera i powód (limit, zły klucz, awaria), gesty, połączenie i utrata połączenia z robotem, zaśnięcie, pobudka, dotyk. Nowe zdarzenie dodajesz wywołaniem `event("…")` w `DeskMateBrain`.

**Tryb debug** (ustawienia → Diagnostyka albo głosowo „tryb debug” / „wyłącz debug”, obsługiwane lokalnie bez modelu AI) dodaje do paska blok informacji technicznych:

`DEBUG ▸ Wzrok: ML Kit, wykrywanie twarzy na urządzeniu · STT: Google (domyślne) · TTS: Samsung TTS (domyślny) · głos pl-pl-x-… · lokalnie · STT czas: 3120 ms (rozpoznanie 410 ms) · LLM czas: 1840 ms · TTS czas: start 120 ms, mówienie 3.4 s`

Nową informację dodajesz wywołaniem `tech("KLUCZ", "wartość")` (pusta wartość usuwa). Usługę rozpoznawania mowy (domyślna, „na urządzeniu (offline)” od Androida 12 albo konkretna zainstalowana) i silnik TTS wybierasz w ustawieniach; głos zmienia się w ustawieniach telefonu.

### 3.6 Logi diagnostyczne

`DiagLog.kt` zapisuje do `files/logs/deskmate.log` (rotacja po 1 MB) metadane rozmów i narzędzi, zdarzenia oraz błędy, w tym ślady stosu. To nie jest dziennik rozmów: ścieżki Live i `Assistant` nie zapisują celowo transkrypcji ani argumentów i treści wyników narzędzi w tych wpisach. Diagnostyka może jednak zawierać komunikaty usług, błędy i starsze wpisy, więc przed udostępnieniem warto sprawdzić raport mimo maskowania znanych sekretów.

Ustawienia → **Logi diagnostyczne**: „Udostępnij logi” (systemowe Udostępnij – np. do aplikacji Claude), „Zapisz w Pobranych” (plik `deskmate-log-…txt` do dołączenia w rozmowie), „Wyczyść”. Raport ma nagłówek: wersja i numer buildu z CI, model telefonu, Android, profil, tryb routera, modele i ustawienia (bez kluczy). Nowy wpis: `DiagLog.i/w/e("Tag", "…")`.

**Wysyłka logów na GitHub:** `LogUploader.kt` zapisuje raport przez GitHub Contents API w skonfigurowanym prywatnym repozytorium, nie wysyła go bezpośrednio do modelu. Można użyć przycisku „Wyślij logi na GitHub”; przy włączonej automatyce raporty są wysyłane po awarii lub nowych błędach, a skonfigurowany tryb debug może aktualizować raport co minutę. Wymagany jest token z prawem zapisu zawartości repozytorium. Pamięć i agenda nie są częścią eksportu ustawień, ale sam eksport konfiguracji może zawierać sekrety — nie publikuj pliku.

## 4. Router modeli AI

Tryb routera dotyczy rozmowy zwykłej, również po awarii Live. Osobne ograniczenia dostawców obejmują też Live, test połączenia i wyszukiwanie przez Gemini. Globalna blokada płatnych lub nieznanych taryf wyklucza Gemini (także Live) oraz Claude; wymaga skonfigurowanego darmowego OpenRoutera. Nie blokuje zwykłych usług sieciowych takich jak Wikipedia, pogoda i MCP. Przed włączeniem sprawdź, czy masz zgodny model zapasowy.

Aplikacja nie jest przywiązana do jednego modelu. `LlmRouter` wybiera dostawcę według trybu z ustawień i sam przełącza się na następnego, gdy coś pójdzie nie tak.

| Tryb | Kolejność prób |
|---|---|
| **Automatycznie** (domyślny) | Gemini (darmowy) → OpenRouter (darmowe) → Claude (płatny, awaryjnie) |
| Najlepsza jakość | Claude → Gemini → OpenRouter |
| Tylko darmowe | Gemini → OpenRouter (nigdy płatny) |
| Tylko Gemini / OpenRouter / Claude | wyłącznie wybrany |

Dostawcy bez klucza są pomijani. Po błędzie dostawca trafia na „ławkę kar”:

| Błąd | Przerwa |
|---|---|
| 429 – limit zapytań | czas z `Retry-After` albo 60 s |
| 402 – brak środków / pakietu | 1 h |
| 401/403 – zły klucz | 30 min |
| 5xx, brak sieci | 30 s |
| 400 – odrzucone zapytanie | bez przerwy, od razu następny |

Historia rozmowy jest w formacie wspólnym (`ai/llm/Model.kt`), więc zmiana modelu w środku rozmowy nie gubi kontekstu ani wyników narzędzi. Aktualnie używany model widać w napisie statusu w lewym górnym rogu.

**Klucze** (wpisuje się je w aplikacji – przytrzymaj palec na oczach):
- **Gemini** – darmowy pakiet z [Google AI Studio](https://aistudio.google.com/apikey); domyślny model `gemini-flash-latest`. W darmowym pakiecie Google może używać danych do ulepszania produktów.
- **OpenRouter** – [openrouter.ai/keys](https://openrouter.ai/keys); domyślnie `openrouter/free`. Router nie ponawia poleceń po usunięciu narzędzi. Do analizy obrazu wybiera jedynie modele z rozpoznaną obsługą obrazu. Sam test tekstowy nie potwierdza zgodności z narzędziami.
- **Claude** – płatne API z [console.anthropic.com](https://console.anthropic.com/). Subskrypcja Claude Pro **nie** obejmuje API.

**Nowy dostawca** (np. Gemini Nano offline na Fold8 Ultra, lokalny model, Mistral): klasa implementująca `LlmProvider` (`buildBody` / `parse` dla formatu API) + wpis na liście w `DeskMateBrain` + test w `ProviderFormatTest`.

## 5. Jak rozwijać

### 5.1 Nowa integracja (np. Gmail lub Slack)

Każda umiejętność to jedna klasa `AssistantTool`:

```kotlin
class WeatherTool : AssistantTool {
    override val name = "get_weather"
    override val description = "Zwraca prognozę pogody dla podanego miasta."
    override val inputSchema = objectSchema(
        "city" to JSONObject().put("type", "string").put("description", "Nazwa miasta"),
        required = listOf("city"),
    )

    override suspend fun run(input: JSONObject): ToolResult {
        val city = input.getString("city")
        // ... zapytanie HTTP (Dispatchers.IO) ...
        return ToolResult.text("W mieście $city: 12°C, pochmurno")
    }
}
```

Potem dopisz ją w `DeskMateBrain.buildTools()`. Model sam zdecyduje, kiedy jej użyć. Zasady:
- Dla nowych akcji nieodwracalnych dodaj podgląd i jawne potwierdzenie na telefonie. Nie zakładaj, że `ToolGate` lub MCP już je wymusza.
- Klucze i tokeny trzymaj w `Settings`, nie w kodzie.
- Długie operacje uruchamiaj na `Dispatchers.IO`.

### 5.2 Nowy gest
1. Firmware: nowa gałąź w `Motion::playGesture()` (`firmware/src/Motion.cpp`).
2. Aplikacja: dopisz nazwę do `GESTURES` w `ai/ExpressionTag.kt` i do listy gestów w promptcie (`Config.SYSTEM_PROMPT`).

### 5.3 Nowa emocja / wygląd oczu
1. Dodaj wartość w `ui/Emotion.kt`.
2. Opisz jej wygląd w `FaceStyle.of()` w `ui/FaceStyle.kt` (otwarcie i nachylenie powiek, uśmiech oczu, usta, kolor, dodatek). Rysowanie w `EyesScreen.kt` korzysta z tych liczb, więc zwykle nic więcej nie trzeba.
3. Dopisz ją do listy min w `Config.SYSTEM_PROMPT` (parser znacznika zna wszystkie emocje z `Emotion.forModel`).

### 5.4 Nowy telefon
Dodaj wpis w `DeviceProfile.kt` (prefiks `Build.MODEL`, pole widzenia kamery) i test w `DeviceProfileTest.kt`.

### 5.5 Zmiana zachowania
Większość „charakteru” jest w dwóch miejscach:
- `Config.SYSTEM_PROMPT` – osobowość, długość odpowiedzi, kiedy gestykulować,
- `Config` – czasy (`ENGAGE_AFTER_MS`, `SLEEP_AFTER_MS`); `HeadController` – histereza i progi ruchu, `DeviceProfile` – pole widzenia i odwrócenie osi.

## 6. Budowanie, testy, wydania

| Co | Jak |
|---|---|
| Lokalnie | otwórz `android/` w Android Studio, uruchom na telefonie (debugowanie USB) |
| Testy jednostkowe | `gradle -p android testDebugUnitTest` – `HeadControllerTest`, `DeviceProfileTest`, `ToolsTest`, `LlmRouterTest`, `ProviderFormatTest` |
| CI | push i PR: testy + artefakt `deskmate-diy-apk` po udanym zadaniu Android ([build.yml](../.github/workflows/build.yml)) |
| Instalacja | udany przebieg na `main` (Android, firmware i Python) → [APK w Releases](https://github.com/arekp/deskmate-diy/releases/latest/download/deskmate-diy.apk), R8, tylko ARM64; zapas: `deskmate-diy-debug.apk` |
| Test robota bez telefonu | `python tools/ble_console.py` → `demo`, `track` |

## 7. Znane ograniczenia i kolejne kroki

| Ograniczenie | Pomysł na rozwiązanie |
|---|---|
| VAD reaguje na poziom dźwięku; systemowe STT może odtwarzać sygnał | sprawdzić fałszywe wyzwolenia i barge-in z głośnikiem robota |
| Historia modelu jest ulotna, opcjonalny dziennik i notatki są szyfrowane w SQLite | sprawdzić retencję, usuwanie i migracje na urządzeniu |
| Fold8 Ultra rozłożony – możliwy wybór złej kamery przedniej | wybór kamery po `CameraCharacteristics` i stanie zawiasu (Jetpack WindowManager) |
| Autostart jest ograniczony przez Androida, a samo połączenie BLE go nie wyzwala | sprawdzić dokowanie, rozruch i powiadomienia na docelowym telefonie |
| Rozpoznawanie mowy zależy od usługi systemowej (chmura) | lokalny Whisper (whisper.cpp) dla prywatności i trybu offline |
| Pełna rozmowa z modelem wymaga sieci; lokalne panele nie | ocenić lokalne modele mowy i LLM na docelowym sprzęcie |
| Ładowarka Anker 313 daje ~5 W | monitorować baterię (`BatteryManager`) i usypiać ekran/kamerę przy niskim poziomie |

Pełna lista: [roadmapa.md](roadmapa.md).
