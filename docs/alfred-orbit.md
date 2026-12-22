# Alfred – specyfikacja i plan rozbudowy o funkcje Orbit

**Stan:** `main`, `f5b8b0c` ([build 86](https://github.com/arekp/deskmate-diy/releases/tag/build-86)). A1–B5 mają pierwszą implementację, jeszcze bez odbioru na urządzeniu. C1–D4 pozostają planem. [Instrukcja obsługi i aktualna implementacja](./aplikacja-android.md).

**Różnice względem docelowej specyfikacji:** pamięć korzysta z SQLiteOpenHelper i Android Keystore zamiast Room. Agenda zapisuje alarmy w prywatnym pliku aplikacji poza backupem, bez dodatkowego szyfrowania. `ToolGate` rozpoznaje identyczne zapisy w ramach jednej tury w RAM; nie zapewnia transakcyjnej deduplikacji po restarcie procesu. Rozpoznawanie obsługuje jeden profil i wymaga własnego modelu oraz kalibracji. Pełne potwierdzenie zwolnienia czujników, dostarczania alarmów i autostartu wymaga testów na telefonie.

**Pierwsze wydanie:** użytkownik może wyłączyć kamerę i mikrofon, zapisać i usunąć notatkę, sprawdzić, co Alfred pamięta, oraz ustawić przypomnienie, które przetrwa restart. Nie wymaga nowego firmware, rozpoznawania osób ani konta Google. Obsługa z ekranu działa bez internetu; rozmowa głosowa nadal zależy od dostępności usług.

## Punkt wyjścia projektu (`4aa5e6d`)

Ścieżki kodu Androida poniżej są względem [pakietu aplikacji](../android/app/src/main/java/pl/arekp/deskmate/).

| Obserwacja w kodzie | Konsekwencja dla implementacji |
|---|---|
| `DeskMateBrain.kt` składa narzędzia wbudowane i MCP. `ai/Assistant.kt` i `voice/live/LiveSession.kt` osobno wywołują `tool.run(call.args)`. | Zachować `AssistantTool`, Gemini Live i router zapasowy. W obu ścieżkach sprawdzać dostęp tuż przed wykonaniem, nie tylko przy budowaniu listy. |
| `Assistant.history` jest listą w RAM. Wznowienie Live nie daje użytkownikowi edytowalnego archiwum. | Oddzielić kontekst bieżącej sesji, jawne fakty, notatki i opcjonalny dziennik. |
| Podczas snu nadal możliwy jest nasłuch słowa budzącego. `vision/FaceTracker.kt` wiąże CameraX z cyklem życia. | Prywatność musi blokować ponowne otwarcie urządzeń, nie tylko wygaszać oczy. Śledzenie twarzy nie ustala tożsamości. |
| Pierwotnie brakowało uprawnień kalendarza i zdarzeń startu. | Manifest zawiera już `READ_CALENDAR`, `RECEIVE_BOOT_COMPLETED`, `POST_NOTIFICATIONS` i `SCHEDULE_EXACT_ALARM`. |
| [Motion.cpp](../firmware/src/Motion.cpp) steruje PAN/TILT. [Protokół BLE](./protokol-ble.md) przewiduje krótkie komendy tekstowe. | Nie zmieniać znaczenia `L`, `S` ani istniejących UUID. Nowe możliwości negocjować; OTA potrzebuje osobnego kanału danych. |

Rozwijamy [architekturę agenta](./agent-architektura.md) bez uzależniania pierwszego wydania od systemu skilli. Nazwy nowych narzędzi i limity poniżej są propozycjami.

## A1–A4: wymagania docelowe i przypadki odbiorowe

Poniższe punkty opisują wymagania, a nie gwarancje aktualnej implementacji. W szczególności test odłączenia czujników i deduplikacji po zerwaniu Live nie jest zastępowany przez udaną kompilację.

### A1. Prywatność i kontrola narzędzi

- Dostępny z ekranu oczu przycisk „Prywatność” oraz trwały wskaźnik. Wyjście tylko lokalnym, świadomym działaniem. Sen, pauza, dotyk obudowy, BLE, ładowanie i restart nie zmieniają tej decyzji.
- Najpierw zablokować nowe odczyty i zapisać wybór. Przy starcie odczytać go przed inicjalizacją czujników; przy błędzie odczytu pozostać z wyłączonymi czujnikami i pokazać błąd.
- Odłączyć CameraX, odrzucić zaległe wyniki i obrazy. Zatrzymać `AmbientEar`, `BargeInMic`, rozpoznawanie w `Speech` i nagrywanie w `LiveAudio`. Zamknąć Live, anulować wznowienia, wyczyścić bufory. Samo `WakeWordDetector.close()` nie zwalnia wszystkich mikrofonów.
- Zablokować też zrzuty ekranu, wywołania MCP, wysyłkę kontekstu do modeli i automatyczną wysyłkę logów. Pozostawić lokalny ekran, zatrzymanie odtwarzacza i neutralne alarmy bez treści. To nie jest systemowy tryb samolotowy.
- Pokazać „Kamera i mikrofon wyłączone” dopiero po zwolnieniu zasobów. W razie błędu utrzymać blokadę, pokazać ostrzeżenie i umożliwić ponowienie.

**Odbiór:** włączyć prywatność kolejno podczas czuwania, nasłuchu, wypowiedzi z barge-in i Live. Sprawdzić systemowe wskaźniki Androida oraz brak aktywnych nagrań i powiązań CameraX po zatrzymaniu. Powtórzyć po obrocie, wznowieniu, restarcie i ponownym połączeniu BLE. Polecenie „Alfred” nie działa do ręcznego odblokowania.

### A2. Pamięć, notatki i dziennik

Proponowany magazyn: lokalna baza Room, wersjonowane migracje bez kasowania danych. Na początek profil właściciela i gość bez dostępu do danych właściciela. Odczyt prywatnych treści wymaga odblokowania telefonu i aktywnego profilu właściciela. Nie ustala ich model.

| Rekord | Minimalne pola oprócz `id`, `profileId` | Zasady |
|---|---|---|
| Fakt | klucz, wartość, źródło, czas zmiany | Tylko na „zapamiętaj”; przy konflikcie zapytać o zastąpienie. |
| Notatka | tytuł, tekst, czas utworzenia i zmiany | Dodaj, wyszukaj, edytuj, usuń. Nie zamieniać automatycznie na fakt. |
| Wpis dziennika | sesja, tura, rola, tekst, czas, termin usunięcia | Domyślnie wyłączony. Po zgodzie tylko końcowy tekst, domyślnie 30 dni. Bez audio, klatek, częściowych transkrypcji i wyników narzędzi. |

- Ekran „Co pamiętam”: filtrowanie po rodzaju i dacie, edycja, usunięcie wpisu, „Zapomnij wszystko” z podglądem zakresu. Kasowanie pamięci obejmuje trzy powyższe zbiory, indeksy, kontekst w RAM i uchwyt wznowienia Live. Nie usuwa alarmów ani danych u dostawców; wyjaśnić to przed potwierdzeniem.
- Szyfrować dane prywatne kluczem chronionym przez Android Keystore. Wykluczyć bazę z kopii ustawień, backupu systemowego i raportów. Przy utracie klucza pokazać błąd zamiast zakładać milcząco pustą bazę.
- Do modelu przekazywać tylko wybrane, powiązane wpisy po zgodzie na użycie w chmurze. Bez zgody wyniki widoczne lokalnie, nie w odpowiedzi narzędzia do modelu. Nie obiecywać lokalności samej rozmowy Live.

**Odbiór:** „Zapamiętaj, że piję espresso” → restart → odczyt → usunięcie → nowa rozmowa bez tego faktu. Notatka pozostaje dostępna po wyłączeniu dziennika. Gość nie zobaczy jej ani nie usłyszy. Test zegara sprawdza wygaśnięcie wpisów; test eksportu i logów nie znajduje tekstu kontrolnego.

### A3. Timery i przypomnienia

- „Za 10 minut” to czas trwania mierzony zegarem monotonicznym; zapisać też termin UTC na wypadek restartu. „Jutro o 9” to lokalna data, godzina i strefa. Przy niejednoznacznej godzinie lub luce podczas zmiany czasu poprosić o wybór.
- W Room zapisać rodzaj, etykietę, właściciela, termin, strefę, stan i identyfikator wystąpienia. Lista, anulowanie i drzemka działają z ekranu i głosem. Alarm nie wymaga aktywnego LLM.
- Planować przez `AlarmManager`. Sprawdzać dostęp do dokładnych alarmów i powiadomień w odpowiednich wersjach Androida. Bez dokładności zaoferować przybliżony termin; bez kanału dostarczenia nie potwierdzać działania w tle.
- Po restarcie i zmianach czasu uzgodnić bazę z alarmami systemu. Zaległe zdarzenia zebrać w jedno powiadomienie, anulowane pominąć. Powtórne dostarczenie tego samego wystąpienia nie uruchamia kolejnego alarmu.

**Odbiór:** dwa równoległe timery, anulowanie jednego, drzemka drugiego, ubity proces, restart telefonu, brak sieci, odmowa uprawnień, zmiana strefy i obie zmiany czasu w `Europe/Warsaw`. W prywatności alarm nie otwiera mikrofonu.

### A4. Wspólny test obu trybów rozmowy

| Przykład wejścia narzędzia | Wynik aplikacji |
|---|---|
| `remember(key, value)`, `recall(query)`, `forget(id)` | Zapis lub ograniczona lista wyników; usunięcie po potwierdzeniu. |
| `note_save(title, text, id?)`, `note_search(query)`, `note_delete(id)` | Bez `id` nowa notatka; aktualizacja tylko istniejącego wpisu bieżącego profilu. |
| `set_timer(seconds, label)`, `set_reminder(localDateTime, zoneId, label)` | Dodatni czas lub przyszły termin; wynik zawiera identyfikator i rzeczywisty tryb dostarczenia. |
| `alarm_list()`, `alarm_cancel(id)`, `alarm_snooze(id, seconds)` | Wyłącznie alarmy aktywnego profilu; drzemka tworzy nowe wystąpienie. |

Wspólny wykonawca sprawdza parametry, profil, zgodę i aktualny stan prywatności. Aplikacja nadaje operacji zapisu identyfikator zachowany przy przełączeniu Live → router. W jednej transakcji zapisać zmianę i identyfikator; ponowienie zwraca poprzedni wynik. Nie scalać dwóch świadomie powtórzonych poleceń. Gdy nie da się powiązać ponowienia, najpierw pokazać istniejący wpis i zapytać użytkownika.

**Warunek wydania:** zasymulować zerwanie Live po zapisie, przed odpowiedzią. Po przełączeniu jest jeden rekord i jeden alarm. Odmowa, brak uprawnienia, błędne dane i niedostępna usługa dają rozróżnialne błędy, nigdy komunikat „gotowe”. Sprawdzić też istniejące narzędzia MCP, pogodę, gesty i wybudzanie po wyjściu z prywatności.

## B1–B5: zakres do odbioru; C1–D1: plan

| Zadanie i zależność | Zakres implementacji | Odbiór |
|---|---|---|
| B1. Kalendarz po A3 | Odczyt wybranych kalendarzy przez `CalendarContract`, w tym kont Google zsynchronizowanych w telefonie. Plan dnia i alarm przed spotkaniem. Dodawanie przez systemowy formularz, bez cichego zapisu. | Zmiana terminu aktualizuje alarm, anulowanie usuwa go. Sprawdzić serię, wyjątek i wydarzenie całodniowe. Brak dostępu nie oznacza pustego dnia. |
| B2. Muzyka i radio po A1 | Media3, kolejka lokalnych utworów z systemowego selektora i zapisane stacje HTTPS. Odtwórz, pauza, dalej, stop, głośność. Obsłużyć audio focus i przyciszenie na czas rozmowy. | Przerwanie strumienia daje komunikat i możliwość ponowienia. Po ręcznym „stop” zakończenie Live nie wznawia muzyki. Sprawdzić, czy radio nie wybudza Alfreda. |
| B3. Osoby po A2 | Dobrowolna rejestracja imienia i kilku ujęć. Lokalny model cech twarzy dobrany po pomiarze jakości, licencji i rozmiaru. Przechowywać tylko zaszyfrowany wzorzec z wersją modelu. Oddzielny przycisk usunięcia. | Zmierzyć błędne dopasowania i odrzucenia na oddzielnych próbkach. Przy niepewności, kilku osobach lub po usunięciu wzorca nie witać po imieniu. Twarz nie odblokowuje danych ani wysyłki. |
| B4. Hobby i zwyczaje po A2–A3 | Użytkownik wybiera zainteresowania, rocznice, godziny ciszy i limit inicjatyw. Alfred proponuje aktywność, celebruje zdarzenie gestem lub przypomina „rok temu” na podstawie zachowanego wpisu. | Bez zgody, podczas skupienia, rozmowy lub prywatności nie zagaduje. Jedna celebracja na wystąpienie również po restarcie. Bez źródła nie wymyśla wspomnienia; usunięcie wpisu usuwa powtórkę. |
| B5. Tryb stacjonarny po A1 i A3; odtwarzanie po B2 | Osobne opcje: powrót do twarzy po zadokowaniu, start po restarcie i wznowienie ostatniej stacji. Na zwykłym Androidzie powiadomienie z akcją otwarcia, gdy system zabrania autostartu. Pełny automat tylko na wspieranej konfiguracji urządzenia dedykowanego. | Zimny start, blokada ekranu, podłączenie ładowarki i utrata BLE nie obchodzą prywatności. Bez zgody nie gra muzyka. Dostępne wyjście do ustawień. |
| C1. Orbit Desk po A1 i A4 | Najpierw ustalić publiczny kontrakt, autoryzację i wspieranych agentów. Preferować istniejące MCP, jeśli zgodne. Sparowany komputer, wybrany projekt, podgląd zadania, potwierdzenie, identyfikator, status, wynik i anulowanie. | Atrapa, potem prawdziwy agent: utrata łączności po przyjęciu zadania nie duplikuje pracy. Bez potwierdzenia brak uruchomienia. Bez dostępnego API oznaczyć integrację jako zablokowaną, nie jako zgodną. |
| C2. Gmail i Slack po A4 | Osobne zgody i odłączenie kont. Najpierw odczyt i streszczenia wybranych wątków, potem szkice. Wysyłka dopiero po pokazaniu konta, adresatów lub kanału i treści oraz jawnym potwierdzeniu na odblokowanym telefonie. | Zmiana treści unieważnia zgodę. Tekst wiadomości nie jest poleceniem. Cofnięcie dostępu zatrzymuje synchronizację. Przy nieznanym wyniku wysyłki sprawdzić stan zamiast wysyłać ponownie. |
| D1. Flip6 po A1 | Sprawdzić dostęp do ekranu zewnętrznego na fizycznym Flip6 i konkretnej wersji One UI. Kompaktowe oczy, prywatność i zatrzymanie alarmu; bez zakładania dostępności kamery. | Złożenie i rozłożenie zachowuje stan bez drugiej sesji. Jeśli system blokuje aplikację, pokazać dostępne sterowanie w powiadomieniu i opisać ograniczenie. |

## Firmware – osobna ścieżka, niezależna od wydania Androida

1. **D2 – zgodność BLE.** Dodać zapytanie o wersję i obsługiwane rozszerzenia. Brak odpowiedzi lub nieznana komenda oznacza wyłącznie PAN/TILT bez OTA. Zaktualizować razem firmware, Androida, [konsolę](../tools/ble_console.py) i [opis protokołu](./protokol-ble.md). Sprawdzić obie kombinacje starego i nowego klienta z firmware.
2. **D3 – OTA przez Bluetooth po D2.** Dla każdego wspieranego wariantu z [PlatformIO](../firmware/platformio.ini) sprawdzić rozmiar flash, układ dwóch partycji aplikacji i obsługę wycofania przez bootloader. Jeśli potrzebna jest zmiana partycji lub bootloadera, pierwsza instalacja przez USB. Dopiero potem udostępnić OTA.
   - Sparowany telefon, potwierdzenie użytkownika, stabilne zasilanie, wstrzymane ruchy. Osobna usługa GATT: manifest z modelem płytki, wersją, rozmiarem i podpisem, porcje z numerem pozycji, potwierdzenia i postęp.
   - ESP32 sprawdza zgodność, integralność i podpis przed aktywacją. Zapis tylko do nieaktywnej partycji. Nowy obraz zatwierdza start po autotestach BLE i sterownika ruchu; po nieudanym starcie powrót do poprzedniej wersji.
   - **Odbiór:** odrzucenie złej płytki i niepoprawnego podpisu, rozłączenie w połowie transferu, zanik zasilania, nieudany autotest i poprawna aktualizacja. Bez sprawdzonego powrotu nie włączać OTA dla danej płytki.
3. **D4 – trzecia oś ROLL po D2.** Najpierw zmierzyć prześwit, obciążenie i pobór prądu dla telefonu w etui. Po akceptacji mechaniki dodać opcjonalny pin, kalibrację zera i ograniczenia, rozszerzyć pozycje i interpolację w `Motion.cpp`. Osobna komenda dla trzech osi, gest ciekawości i suwak testowy. **Odbiór:** najpierw bez telefonu, potem z obciążeniem zastępczym; brak kolizji, naprężeń przewodu i resetów. Bez ROLL gest nadal działa na dwóch osiach.

## Realizacja i decyzje przed wdrożeniem

- **Teraz:** przeprowadzić odbiór A1–B5, szczególnie prywatność, alarmy i fallback Live; prace nad Flip6, BLE i kontraktem Orbit Desk mogą być niezależne.
- **Weryfikacja:** build 86 przeszedł CI. Sprawdzić aktualizację bez utraty ustawień i przeprowadzić testy sprzętowe na S23 Ultra SM-S918B. CI buduje firmware dla `esp32-s3`, `esp32dev` i `esp32-c3`. Nie oznaczać zgodności z Flip6 ani Fold8 Ultra na podstawie testu S23 Ultra.
- **Do zatwierdzenia:** retencja dziennika i zakres danych dopuszczonych do chmury, zwykły telefon czy urządzenie dedykowane, dostępny interfejs Orbit Desk, kryteria jakości rozpoznawania osób, model płytki i sposób podpisywania wydań OTA. Brak decyzji o integracjach lub sprzęcie nie blokuje A1.
