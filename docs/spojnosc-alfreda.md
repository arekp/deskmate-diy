# Alfred – spójność rozmowy, modeli i narzędzi

**Specyfikacja 1.0, 22.12.2026. Status: propozycja do wdrożenia, nie opis wydanej aplikacji.**

Po zmianie modelu Alfred ma rozumieć dalszy ciąg rozmowy, respektować te same zgody i wiedzieć, czy wykonał polecenie. Jeśli nie zna wyniku, ma to powiedzieć zamiast ponawiać zapis.

Punkt wyjścia: [aplikacja Android](./aplikacja-android.md). Dokument doprecyzowuje [wymagania A1–B5](./alfred-orbit.md), nie zastępuje ich odbioru. W zakresie współpracy modeli i narzędzi poniższe wymagania mają pierwszeństwo przed [koncepcją agenta](./agent-architektura.md).

## 1. Co zostaje, co łączymy

| Dziś | Docelowa odpowiedzialność |
|---|---|
| `DeskMateBrain` wybiera Live albo tryb zwykły. `LiveSession` wznawia sesję, `Assistant` przechowuje osobną historię. | `DeskMateBrain` utrzymuje kontekst i stan tury. Oba tryby korzystają z niego; uchwyt Live i format historii dostawcy są tylko pomocą techniczną. |
| `Assistant` i `LiveSession` osobno obsługują wywołania narzędzi. | Zachować oba protokoły. Rozszerzyć `AssistantTool` i `ToolGate` o wspólną kwalifikację, kontrolę i wynik operacji. |
| Live widzi wszystkie MCP, tryb zwykły filtruje je przez `HomeIntent`. | Jeden katalog funkcji i reguły dostępu. Sposób przekazania definicji zależy od protokołu. |
| `Config` zawiera dwie wersje instrukcji Alfreda. | Wspólne zasady i osobowość, osobne instrukcje głosu i tekstu. |
| `LlmRouter` steruje trybem zwykłym. Live i `WebSearchTool` osobno korzystają z Gemini. | Jawnie rozdzielić preferencje trybu zwykłego od ograniczeń obowiązujących wszystkie wywołania modeli. |
| Istnieją `personal`, `schedule`, lokalne inicjatywy i MCP. | Nie tworzyć drugiej pamięci, harmonogramu ani klienta MCP. Przyszły skill opisuje kolejność istniejących czynności. |

Nie przepisujemy aplikacji na nowy `AgentRuntime`. Poza zakresem: nowe modele, wielu agentów, realizacja Orbit Desk, Gmaila i Slacka, firmware i CAD. Wybudzenie, VAD, rozpoznawanie osoby, OCR i ruch głowy pozostają lokalne. Nie dodajemy wywołania LLM tylko po to, by wybrać model.

## 2. P0 – ciągłość i bezpieczne wykonanie

### R1. Jedna rozmowa, wiele tur

- Aplikacja nadaje `conversationId` rozmowie, `turnId` każdemu nowemu poleceniu i `operationId` każdej odrębnej czynności zmieniającej stan. Przełączenie modelu nie zmienia tych identyfikatorów. Identyfikator wywołania nadany przez dostawcę nie zastępuje `operationId`.
- W RAM przechowujemy zakończone pary pytanie–odpowiedź do limitu `Config.HISTORY_LIMIT` wiadomości, bieżący temat, ostatni wskazany obiekt oraz statusy czynności. Usuwamy najstarsze całe pary. Częściowe napisy Live nie są kolejnymi pytaniami. Przerwanej odpowiedzi nie zapisujemy jako zakończonej.
- Przy zmianie trybu przekazujemy tylko potrzebny, dozwolony kontekst tekstowy. Nie przenosimy surowego audio, obrazów ani technicznych komunikatów innego dostawcy. Po turze wykonanej poza Live nie wznawiamy nieaktualnego uchwytu; zakładamy nową sesję z aktualnym kontekstem. Nie przekazujemy tej samej historii jednocześnie przez uchwyt i tekst.
- Po 10 minutach bezczynności, zmianie profilu, wejściu w prywatność lub „Zapomnij wszystko” usuwamy kontekst, oczekujące potwierdzenia, wybór domeny i uchwyt Live. Odrzucamy spóźnione zdarzenia starej sesji. Restart nie odtwarza rozmowy z dziennika.
- Fakty, notatki i opcjonalny dziennik pozostają w `personal`. Zapis dziennika najwyżej raz na turę, tylko po włączeniu. Zgoda na zapis nie oznacza zgody na udostępnienie. Bez zgody na chmurę prywatny wynik pozostaje lokalny, także przy zmianie dostawcy i ponowieniu.

### R2. Kiedy przełączyć tryb

`LiveSession` musi odróżnić przyczynę zakończenia od stanu wykonania. Decyzję podejmuje aplikacja, nie model.

| Zdarzenie | Wymagane zachowanie |
|---|---|
| Nie udało się połączyć lub otworzyć mikrofonu Live | Zwolnić zasoby Live, zastosować dotychczasową przerwę 3 min przed ponowną próbą Live. Uruchomić tryb zwykły, jeśli dozwolony. Gdy brak pełnego tekstu, poprosić o powtórzenie zamiast zgadywać. |
| Awaria w trakcie tury, pełne polecenie, brak rozpoczętego zapisu | Przekazać tę samą turę do trybu zwykłego najwyżej raz. Bez automatycznego powrotu do Live w tej turze. |
| Awaria po rozpoczęciu zapisu | Najpierw ustalić wynik według R3. Nie wysyłać całego polecenia do ponownego wykonania. Dla kilku czynności rozliczyć każdą osobno. |
| Zerwanie między turami | Zachować dozwolony kontekst do następnej wypowiedzi. Nie odtwarzać ostatniego polecenia. |
| Cisza, pożegnanie, stop, dotyk kończący rozmowę, ustawienia lub prywatność | Zakończyć bez przełączenia i bez wznowienia mikrofonu w ramach tej tury. Prywatność ma pierwszeństwo przed ponowieniem. |
| Brak dozwolonego wykonawcy | Powiedzieć lokalnie lub pokazać, czego nie można zrobić i dlaczego. Nie rozszerzać zgód. |

### R3. Wspólne wykonanie i ponowienia

1. Obie ścieżki przekazują do `ToolGate` identyfikator tury, narzędzie i argumenty. Sprawdzić aktywność tury, profil, uprawnienia, zgodę, parametry i prywatność przed wykonaniem oraz ponownie po oczekiwaniu na zgodę lub blokadę. Spóźnione wywołanie nie może trafić do nowej tury.
2. Katalog rozróżnia odczyt, zmianę stanu i działanie wymagające potwierdzenia. Jawne polecenie wystarcza do zwykłego zapisu notatki lub timera. Usunięcie zbiorcze i niezidentyfikowana akcja MCP wymagają pokazania celu i parametrów oraz potwierdzenia. Zmiana parametrów unieważnia zgodę. Odmowa, anulowanie lub koniec tury oznaczają brak wykonania.
3. Przed zapisem nadać `operationId`. Powiązać go z profilem, narzędziem i ustalonymi argumentami, w tym bezwzględnym terminem alarmu. Powtórzenie tej samej operacji zwraca jej stan, również przy równoległych żądaniach. Inne argumenty pod tym samym ID to konflikt. Dwa świadome polecenia otrzymują dwa ID. Samo podobieństwo tekstu nie uzasadnia scalenia.
4. Rozróżniać: **oczekuje**, **w toku**, **wykonano**, **odmowa**, **błąd bez skutku**, **wynik nieznany**. Tylko potwierdzone wykonanie pozwala powiedzieć „gotowe”. Przy niejasnym powiązaniu z poprzednią operacją pokazać istniejący wpis lub zapytać, czy wykonać nową czynność.

| Miejsce zapisu | Jak ustalić wynik po awarii lub restarcie |
|---|---|
| Pamięć lokalna | W tej samej transakcji zapisać zmianę i ID z wynikiem. Po ponowieniu odczytać wynik bez kolejnego wpisu. |
| Agenda i alarm Androida | Trwale powiązać rekord z ID i terminem przed rejestracją. Po restarcie uzgodnić rejestrację pod tym samym identyfikatorem alarmu. Sam zapis rekordu nie potwierdza zaplanowania alarmu. |
| Kalendarz systemowy, odtwarzacz, MCP | Wykorzystać identyfikator lub odczyt stanu, jeśli jednoznacznie potwierdza skutek. Gdy usługa nie zapewnia takiej możliwości, nie ponawiać automatycznie. Komunikat: „Nie wiem, czy udało się wykonać polecenie. Sprawdźmy stan przed kolejną próbą”. |

Trwałe dane rozliczenia nie są historią rozmowy. Przechowywać minimalne ID, stan i odwołanie do obiektu, bez kopii treści. Usunięcie wpisu nie może spowodować odtworzenia go przez zaległe żądanie. Nie obiecujemy jednokrotnego wykonania w obcej usłudze bez wsparcia jej API.

## 3. P1 – wybór modeli, dostępność funkcji i koszty

### R4. Co oznaczają ustawienia

| Ustawienie | Zakres i zachowanie |
|---|---|
| Rozmowa głosowa | Domyślnie Gemini Live, także z modelami zapasowymi Live. Po wyłączeniu lub wykluczeniu Gemini przez globalne ograniczenie użyć trybu zwykłego. |
| Model trybu zwykłego | Zachować `AUTO`: Gemini → darmowy OpenRouter → płatne Claude API, o ile skonfigurowane i dozwolone. Zachować pozostałe tryby routera. Opisy „Tylko…” doprecyzować: „w trybie zwykłym”. |
| Ograniczenia wszystkich wywołań AI | Proponowana osobna lista dozwolonych dostawców i blokada płatnych wywołań. Obejmuje Live, router, ponowienia, równoległe zapytania i wywołania modeli wewnątrz narzędzi, w tym `web_search`. Nie zastępuje zgód na serwery MCP ani ustawień usług Androida. |

Kolejność: prywatność i zgody → ograniczenia globalne → wymagane możliwości → preferencja trybu → dostępność. Sprawdzać przed każdym wysłaniem. Zaostrzenie ograniczenia zamyka niedozwoloną sesję i unieważnia jej uchwyt. Gdy Gemini jest zabronione, wyszukiwanie może użyć wyłącznie dopuszczonej alternatywy. Brak alternatywy to jawna niedostępność funkcji.

Aktualizacja i import starszej kopii zachowują dotychczasowy zakres ustawień i klucze. Nie zamieniać po cichu wyboru routera na blokadę globalną. Pokazać podsumowanie: głos, tryb zapasowy, dodatkowe usługi AI. Włączenie blokady płatnych wywołań wyklucza także modele o nieznanym koszcie; sama nazwa dostawcy nie potwierdza bezpłatności. Nie obiecywać kontroli rachunku po stronie operatora.

### R5. Zgodność modelu z zadaniem

- Zwykła rozmowa wymaga tekstu, wykonanie polecenia – obsługi wymaganych narzędzi, analiza zrzutu – obrazu. Wymagania sumują się. Sprawdzić je także w kolejnej rundzie po uzyskaniu obrazu lub wyniku. Nie wysyłać obrazu bez zgody na dany cel.
- `OpenRouterProvider` nie może traktować każdego HTTP 400 jako braku obsługi narzędzi. Ponowienie bez narzędzi tylko dla rozmowy niewymagającej akcji i rozpoznanego błędu zgodności. W pozostałych przypadkach wybrać zgodnego dostawcę lub zgłosić ograniczenie. Nie scalać poprawnej odpowiedzi tekstowej z potwierdzeniem operacji.
- Zachować obsługę limitów i awarii routera. Po 5 s wolno zapytać równolegle tylko kolejny dozwolony, zgodny, darmowy model. Wyłącznie zwycięska odpowiedź trafia do wykonawcy narzędzi. Przegrana nie zmienia historii ani stanu.

### R6. Katalog funkcji i instrukcje

Każda funkcja ma stabilną nazwę, domenę, źródło, wymagane możliwości, rodzaj skutku i zasady potwierdzenia. Dla tej samej funkcji wskazać jedno źródło wykonania. Nie wysyłać równocześnie zapisu do wbudowanego kalendarza i odpowiednika MCP. Przy niejednoznacznym celu dopytać.

`HomeIntent` wybiera domenę domu, nie decyduje o dostępności całego MCP. W obu trybach dostępne są te same dozwolone funkcje podstawowe i sposób wyboru domeny. Dla Live ze stałą listą narzędzi można udostępnić wybór funkcji z katalogu przez wspólne narzędzie pośredniczące. Nie wymagać identycznych pakietów JSON. Po zmianie konfiguracji odrzucone narzędzie nie zadziała nawet ze starej listy.

W `Config` złożyć instrukcje z części wspólnej (Alfred, polski, zwięzłość, zasady zapisu, odmowy i wiarygodność wyników), dostępnych funkcji oraz dodatku dla trybu. Live zachowuje `express` i `end_conversation`, tekst – `ExpressionTag`. Nie deklarować dostępu do internetu, ekranu lub domu, jeśli funkcja jest niedostępna.

### R7. Diagnostyka

Rozszerzyć `DiagLog`, nie tworzyć drugiego dziennika. Mierzyć osobno tury, próby według modelu i celu, przyczyny przełączeń, czas do pierwszej odpowiedzi, ponowienia, zapytania równoległe i wyniki operacji. Tokeny raportować tylko z danych API; brak danych oznaczyć jako „brak danych”, nie zero. Bez transkrypcji, argumentów, wyników, obrazów, kluczy i uchwytów sesji. Jedna tura może mieć kilka prób, ale jeden wynik końcowy.

## 4. Kolejność wdrożenia i odbiór

Najpierw wdrożyć R1 i R3, następnie włączyć kontynuację przerwanej tury z R2. Do tego czasu nie odtwarzać automatycznie zapisów. R4–R7 wdrażać przed rozszerzeniem katalogu o nowe integracje. Poniższe przypadki są wymaganiami, nie wynikami testów.

| ID | Próba | Warunek zaliczenia |
|---|---|---|
| P0-01 | „Jadę do Krakowa”, zmiana trybu, „Jaka tam będzie pogoda?”; powtórzyć w odwrotną stronę, dziennik wyłączony | Narzędzie otrzymuje Kraków w obu kierunkach. Po wygaśnięciu sesji bez innego kontekstu Alfred dopytuje. |
| P0-02 | Odmowa połączenia, zerwanie po pełnym pytaniu, zerwanie po fragmencie, celowy stop | Odpowiednio: tryb zwykły, jedna kontynuacja, prośba o powtórzenie, brak ponowienia. |
| P0-03 | Zerwać Live po zapisie przypomnienia, przed odpowiedzią. Powtórzyć po restarcie procesu i po awarii przed rejestracją alarmu | Jeden rekord, jeden aktywny alarm, jedno powiadomienie o czasie. Drugie świadome polecenie tworzy osobny rekord. |
| P0-04 | Dwa równoległe wywołania zapisu notatki; następnie zmienione argumenty pod tym samym ID | Jeden wpis, jednakowy wynik obu prób; zmiana argumentów odrzucona. |
| P0-05 | Atrapa MCP wykonuje akcję i zrywa połączenie bez możliwości odczytu stanu | Jedno wywołanie, wynik nieznany, bez „gotowe” i automatycznej powtórki. |
| P0-06 | Prywatność podczas oczekiwania na zgodę, następnie spóźniony wynik i ponowne wybudzenie po ręcznym odblokowaniu | Brak nowego zapisu, wznowienia starej rozmowy i ujawnienia wyniku. Czujniki zwolnione zgodnie z A1. |
| P0-07 | Dwie akcje w turze, pierwsza zakończona, druga przerwana; osobno test „Zapomnij wszystko” | Pierwsza nie powtarza się, druga ma osobny status. Po kasowaniu kontekst nie wraca; istniejący alarm pozostaje. |
| P1-01 | Stara kopia z Live i „Tylko Claude” w routerze; następnie globalnie wykluczyć Gemini i wywołać wyszukiwanie | Po imporcie dotychczasowe zachowanie; po wykluczeniu zero nowych żądań Gemini ze wszystkich ścieżek. |
| P1-02 | OpenRouter odrzuca narzędzia przy ustawianiu alarmu; osobno model bez obsługi obrazu | Brak odpowiedzi zastępującej akcję i wysyłki obrazu do niezgodnego modelu. Zgodny zamiennik albo jawny brak funkcji. |
| P1-03 | Atrapa MCP spoza domu, następnie cofnięcie dostępu w trakcie sesji | To samo polecenie działa w obu trybach, po cofnięciu zero wykonań. |
| P1-04 | Wolny model, szybszy model zapasowy, blokada płatnych prób | Dwie dozwolone próby, jedna tura, jedno wykonanie, zero płatnych prób. Raport nie zawiera danych wejściowych. |
| P1-05 | Brak internetu i MCP; porównać instrukcje i wyjście obu trybów | Te same ograniczenia i osobowość, brak obietnic niedostępnych funkcji, gest wykonany raz i niewypowiedziany. |

**Dowód odbioru:** reguły sprawdzić w testach JVM z kontrolowanym zegarem, atrapami dostawców i licznikami wywołań. Rozszerzyć istniejące testy `ToolGate`, `LlmRouter`, `LiveProtocol`, MCP i kopii konfiguracji. Na Galaxy S23 Ultra SM-S918B sprawdzić dodatkowo przełączenie mikrofonu, prywatność, restart, rzeczywiste dostarczenie alarmu i aktualizację bez utraty danych. Dla każdego przypadku odnotować numer buildu, środowisko, wynik i zaobserwowane liczby. Brak testu na urządzeniu oznacza „nie sprawdzono”, nie zaliczenie.
