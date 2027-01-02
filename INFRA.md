# Fire Academy — infrastruktura

> Wydzielone z `CLAUDE.md`. Serwer produkcyjny, JVM, kopie zapasowe, CI/CD, zmienne środowiskowe.
> Porty dev zostały w `CLAUDE.md` (sekcja „Local Dev Workflow").

## Infrastruktura

### Serwer produkcyjny
- **Swap 2 GB — krytyczny przy ograniczonej pamięci (bez tego OOM).** Uruchamia go `deploy.yml` przy każdym Deployu (`sudo -n bash setup-swap.sh`; brak sudo bez hasła = ostrzeżenie, deploy idzie dalej). Skrypt w `fire-academy-hub/`, idempotentny: 2 GB `/swapfile`, swappiness 10, utrwalone w fstab + sysctl. Ręcznie: `sudo bash setup-swap.sh`
> ⚠️ **Obraz backendu ma domyślny profil `prod`, nie `docker`.** Wcześniej `Dockerfile` ustawiał `SPRING_PROFILES_ACTIVE=docker` — profil, którego **żaden `application-docker.yml` nigdy nie definiował**. Na produkcji ratował to compose (`${SPRING_PROFILES_ACTIVE:-prod}`), ale każde uruchomienie obrazu bez compose (debug na serwerze, nowe środowisko) startowało po cichu **bez ustawień produkcyjnych**: pula 8 zamiast 5, brak `max-connections` broniącego pamięci, gadatliwe logi i CORS na `http://localhost:*`. Nic nie ostrzegało. Domyślna wartość ma być tą samą odpowiedzią co compose, nie pułapką.

- **JVM tuning backendu (mem_limit 384m).** ENTRYPOINT w `fire-academy-backend/Dockerfile`: `-XX:MaxRAMPercentage=55.0` (~211 MB heap; + non-heap ~120 MB mieści się w 384 MB z zapasem — przy 75% było ~288 MB heap → ~408 MB > limit = ryzyko OOM-kill i wypychania bezczynnego heapu do swapu), `-XX:MaxMetaspaceSize=128m`, `-XX:+ExitOnOutOfMemoryError`, `-XX:TieredStopAtLevel=1` (C1-only JIT — skraca start na 2 vCPU; wdrożone 2026-06-20, start 103→64 s). Kontener chodzi jako **non-root** (`USER app`). **Bez wymuszonego `-XX:+UseG1GC`** — poniżej 2 GB RAM JVM ergonomicznie wybiera lekszy SerialGC (mniej pamięci natywnej niż G1 na ciasnym boxie). `$JAVA_OPTS` zachowany jako passthrough; w `docker-compose.prod.yml` `JAVA_OPTS=""` (po upgradzie RAM można tam wstawić `-XX:+UseG1GC`).
- **Soak zapisów 2026-10-25: wycieku nie ma, ale proces pod obciążeniem nie mieści się w 384 MB.** 3 h na klonie produkcji, ~4 operacje/s po ścieżkach zapisu (trening: dodanie/edycja/usunięcie, zdjęcie w wątku, ukończenie z RPE, waga, zapis na wydarzenie i anulowanie, plan trenera, odczyty), 119 071 żądań, p95 48 ms, zero ERROR. Sterta przypięta blisko produkcji (`-Xmx200m` wobec ~211 MB z 55% × 384m, SerialGC): podłoga po pełnym GC **51,6–58,2 MB bez trendu**, metaspace 110,5→110,7 MB, klasy płasko. Cały proces stał na **~440 MB RSS (anon)** przez ostatnie 1,5 h, czyli stabilnie — tylko że ponad `mem_limit`. Pozycja „non-heap ~120 MB” wyżej jest zaniżona: sam metaspace to ~111 MB, a do tego code cache, stosy wątków i bufory natywne dekodowania zdjęć. Test szedł z limitem 2 GB, więc to pomiar bez presji. Na produkcji nadmiar idzie do swapu (compose nie ustawia `memswap_limit`, więc Docker pozwala na 2× `mem_limit`), a nie kończy się zabiciem — przy realnym, dużo mniejszym ruchu. **Po migracji na większą maszynę dać backendowi ≥ 512m.**
  > ⚠️ **Pamięci tego obrazu nie mierzy się na Macu z Apple Silicon.** Obraz jest tylko amd64, więc chodzi pod Rosettą, a ta pod obciążeniem dokłada ~150 MB pamięci natywnej co 5 minut (bloki po 128 MB poza stertą) i kontener ginie z OOM — przy 384m po 32 min, przy 768m po 4,5 min — co wygląda jak wyciek aplikacji, a nim nie jest. Pomiar: `docker cp` jara z obrazu i uruchomienie go na `eclipse-temurin:25-jre-alpine` (arm64) z tą samą linią `java …` z `Dockerfile`. Przy podniesionym limicie dopisać `-XX:+UseSerialGC`: przy 2 GB i ≥2 CPU JVM sam wybiera G1, inaczej niż produkcja.
- **Zapora originu: porty 80/443 odpowiadają tylko Cloudflare. Jest w repo i instaluje ją Deploy** (od 22.12.2026, wersja 0.5.58; wzór: mocny-grzbiet). Bez niej każdy, kto zna adres serwera, omija reguły Cloudflare. Dwie warstwy, jedna lista adresów — linie `set_real_ip_from` w `fire-academy-frontend/nginx.conf`:
  1. **nginx** wierzy `CF-Connecting-IP` tylko od adresów Cloudflare (`real_ip_header`), a każdy blok proxy **nadpisuje** `X-Forwarded-For` i `CF-Connecting-IP` sprawdzonym `$remote_addr`. Limit logowania trzyma się więc także wtedy, gdy zapora jest wyłączona. Pilnuje `nginxForwardedHeaders.test.ts`.
  2. **Zapora** `fire-academy-hub/origin-firewall.sh`: własny łańcuch `FA-ORIGIN` wpięty w `DOCKER-USER`, dopasowanie `--ctstate DNAT` (Docker publikuje porty przez NAT, więc `INPUT`/ufw tego ruchu nie widzi; bez `DNAT` reguła łapałaby też wyjścia aplikacji — HaveIBeenPwned, YouTube, Google). Deploy wgrywa ją przy każdym wdrożeniu (`setup-origin-firewall.sh`: lista IPv4 wycięta z `nginx.conf` do `/etc/fa-origin-firewall/cloudflare-v4.txt`, usługa systemd `fa-origin-firewall` przywraca reguły po restarcie). Lista krótsza niż 10 zakresów = nic nie zmienia. Błąd instalacji to ostrzeżenie `WARN: origin firewall` w logu Deployu, **nie czerwony Deploy** — po zmianie zapory zajrzeć do logu. Ruch z samego serwera (smoke test, health check) i SSH nie są objęte.
  3. Porty wystawione **tylko na IPv4** (`"0.0.0.0:80:80"`, `"0.0.0.0:443:443"` w `docker-compose.prod.yml`). Przy samym `"80:80"` Docker otwiera je też na IPv6, poza zaporą.

  **Wyłączenie awaryjne:** `sudo /usr/local/sbin/fa-origin-firewall.sh --remove` — działa od razu, ale tylko do restartu maszyny lub Dockera albo do następnego Deployu. Żeby przetrwało restart, najpierw `sudo systemctl disable --now fa-origin-firewall`. Włączenie z powrotem: `sudo systemctl enable fa-origin-firewall && sudo systemctl restart fa-origin-firewall`.

  **Nowy zakres Cloudflare** dopisać do `nginx.conf`, podbić `VERSION`, Deploy — brak zakresu = błąd 522 dla odwiedzających z tej lokalizacji. Listę porównuje co poniedziałek `.github/workflows/cloudflare-ips.yml` (czerwony przebieg = lista się rozjechała).

  **Poprzedniczka:** od 22.06.2026 to samo robiła ręczna usługa `fa-cf-firewall` (reguły wprost w `DOCKER-USER`, zapisane też w `/etc/iptables/rules.v4`; stan odczytany z serwera 22.12.2026). `setup-origin-firewall.sh` zdejmuje ją, gdy nowa już działa: stary skrypt czyścił cały `DOCKER-USER`, więc razem by się gryzły. Kopia sprzed zmiany: `/etc/iptables/rules.v4.before-fa-origin`.

  **Nowa maszyna:** zaporę postawi pierwszy Deploy. W liście bezpieczeństwa VCN w Oracle otworzyć ingress TCP 22, 80 i 443. **Pierwszy Deploy stawia zaporę tylko wtedy, gdy Docker już działa**; inaczej zostawi ostrzeżenie w logu i trzeba go powtórzyć. Sprawdzenie z innej maszyny: `curl -sk -m 8 https://<IP serwera>/` ma nie odpowiedzieć, a <https://fireworkout.pl/> ma dawać 200.
- **Mail health poza liveness probe.** `management.health.mail.enabled=false` w `application.yml` (domyślnie, niezależnie od env). Wolny SMTP (~10 s) przekraczał 5 s timeout docker healthchecka `/actuator/health` → fałszywe „unhealthy" → zbędny restart. Maile nie są liveness-critical. (W compose env `MANAGEMENT_HEALTH_MAIL_ENABLED=false` zostaje jako redundantny, jawny override.)

### Kopie zapasowe

`fire-academy-hub/fire-academy-backup.sh` — cron roota 03:00, zrzut całej bazy + wolumen uploadów,
wysyłka na `gdrive-crypt:` (**remote typu `crypt`**, więc rclone szyfruje przed wysłaniem — to jest
to, co obiecuje sekcja 7 polityki prywatności). Lokalnie 7 dni, na Dysku 40 — Dysk (15 GB) dzielą
fire-academy, climbing i anovastudio, a przy 90 dniach skończyłoby się na nim miejsce (09.10.2026).
Archiwum uploadów powstaje **tylko gdy pliki się zmieniły** (odcisk: ścieżka, rozmiar, data
modyfikacji), najrzadziej co 30 dni — każde jest pełne, a odtworzenie bierze najnowsze archiwum
nie późniejsze niż zrzut (szczegóły w RESTORE.md).
**Odtwarzanie: [`fire-academy-hub/RESTORE.md`](fire-academy-hub/RESTORE.md).** Skrypt jedzie na
serwer przez `deploy.yml`, tą samą drogą co `nginx.conf` — wcześniej istniał **wyłącznie** na
maszynie produkcyjnej, czyli był jedynym plikiem w systemie kopii bez własnej kopii.

> ⚠️ **`rclone copy`, NIGDY `sync`.** `sync` doprowadza cel do identyczności ze źródłem, **łącznie
z kasowaniem** — a skrypt przycina lokalnie do 7 dni, więc następnego dnia `sync` usuwał te same
pliki na Dysku. Efekt był podwójny: realne archiwum to było 7 dni (błąd zauważony po tygodniu =
nie ma z czego wracać), a cokolwiek zniszczyłoby `/backups` na serwerze propagowało się do chmury
w ciągu doby — czyli kopia off-site chroniła przed wszystkim oprócz katastrofy, dla której powstała.
Zdalną historię przycina osobna, dużo wolniejsza linijka (`rclone delete --min-age 40d`).

> ⚠️ **Zrzut dostaje właściwą nazwę dopiero po sprawdzeniu markera `PostgreSQL database dump
complete`.** Powłoka tworzy plik, zanim `pg_dump` cokolwiek odda, więc przerwany zrzut zostawia coś,
co wygląda dokładnie jak kopia. **Sam test gzipa tego nie łapie** — obcięty zrzut zwykle jest
poprawnym plikiem gzip (sprawdzone: `gunzip -t` przechodzi), po prostu SQL w środku urywa się w
połowie. Praca idzie do `.part`, marker jest jedynym tanim dowodem, że baza doszła do końca. Archiwum
plików analogicznie: `tar tzf` czyta je z powrotem, zanim dostanie prawdziwą nazwę.

> ⚠️ **Cisza jest awarią, więc pilnujemy ciszy.** `set -e` kończy skrypt bez słowa, a poczta crona
do roota na maszynie w chmurze nie dociera nigdzie — kopie potrafią przestać powstawać w marcu i
zostać zauważone w sierpniu. Skrypt pinguje zewnętrzny monitor po **udanym** przebiegu i na `/fail`
przy błędzie; brak sygnału zapala alarm po ich stronie. To wykrywa też przypadki, których żaden mail
o błędzie nie zgłosi: wyłączonego crona, wyłączoną maszynę, skasowany skrypt. URL to sekret —
`/etc/fire-academy-backup.env` na serwerze (chmod 600), **nigdy w repo**; brak pliku = ping po cichu
pomijany, więc skrypt działa i bez niego.

### CI/CD (GitHub Actions)

> ⚠️ **Obrazy PAKUJĄ artefakt, który przeszedł testy — nie budują własnego.** Wcześniej oba
> `Dockerfile`'e kompilowały aplikację od nowa (`RUN ./gradlew bootJar -x test`, `COPY . .` +
> `npm run build`), mimo że sąsiedni job w tym samym przebiegu dopiero co to zrobił. To nie była
> kwestia czasu, tylko tego, że **testowana i wdrażana była inna kompilacja**, na innej maszynie
> (front dodatkowo na innym Node: suite na 24, obraz na `FROM node:26-alpine`), a tej drugiej nic
> nigdy nie uruchomiło. Teraz `app.jar` i `dist/` powstają w jobie testowym i jadą do joba `docker`
> jako artefakt workflow (`upload-artifact` / `download-artifact`, `if-no-files-found: error`),
> a `Dockerfile`'e mają wyłącznie warstwę runtime. **Dockerfile, który kompiluje, to regres.**
>
> **Ręczny build obrazu na laptopie wymaga wcześniejszego zbudowania artefaktu** (compose dev nie
> buduje obrazów, więc jedyną zautomatyzowaną ścieżką jest CI):
> ```bash
> cd fire-academy-backend && ./gradlew clean bootJar && cp build/libs/*.jar app.jar && docker build -t fire-academy-backend .
> cd fire-academy-frontend && nvm use && npm ci && npm run build && docker build -t fire-academy-frontend .
> ```
> `clean` nie jest ozdobnikiem: `build/libs` trzyma po jarze na każdą kiedykolwiek zbudowaną wersję,
> a `assemble` dokłada `-plain.jar` **bez `Main-Class`**, który sortuje się *przed* właściwym — czyli
> `cp build/libs/*.jar` bez `clean` potrafi wybrać jar budujący poprawny obraz, który umiera na
> starcie. W CI pilnuje tego asercja `-eq 1`.
> Przed zbudowaniem obrazu job `docker` sprawdza jeszcze dwie rzeczy, bo to ostatni moment, w którym
> są tanie: że artefakt w ogóle dojechał w oczekiwanym układzie (`app.jar` / `dist/index.html`, nie
> `dist/dist`) i że **jar deklaruje w środku tę wersję, którą właśnie tagujemy** — ta druga asercja
> łapie od drugiej strony dokładnie tę usterkę, którą naprawia `inputs.property` w `build.gradle`.
> Oba `.dockerignore` są **deny-by-default** (`*` + wyjątek na to, co obraz kopiuje) — lista wykluczeń
> wymaga dopisywania każdego nowego katalogu, lista jednego wpuszczonego nie ma jak się zestarzeć.

> ⚠️ **Wersja frontu: `fire-academy-frontend/.nvmrc` jest jedynym źródłem prawdy** (dziś `26`),
> czytany przez `setup-node` (`node-version-file`). Po przeniesieniu builda do CI obraz nie zawiera
> już Node'a, więc nie ma drugiego miejsca, które mogłoby się rozjechać. Zmiana wersji = zmierzyć
> suite, nie założyć: przy vitest 5 / jsdom 30 node 26 przechodzi 258/258 (w bliźniaczym repo na
> vitest 4 ta sama wersja wywalała 32 testy przez globalny `localStorage`).

- `ci-backend.yml` / `ci-frontend.yml`: testy przy push/PR na main + **skan CVE obrazu (Trivy, `ignore-unfixed`)**. Uwaga na dwa progi, bo to nie jest jeden krok: **raport SARIF bierze HIGH i CRITICAL i nigdy nie wywala builda** (`exit-code: 0`, ląduje w zakładce Security), a **bramka bierze wyłącznie CRITICAL i wywala** (`exit-code: 1`). Czyli HIGH jest widoczne, ale nie blokuje — świadomie, żeby build nie czerwienił się od podatności, na które nie ma jeszcze łatki w obrazie bazowym. Tylko na merge'u do `main`, nie blokuje `deploy.yml`; znalezisko = czerwony build proszący o bump obrazu bazowego. Nie wracać do `exit-code: 0` w bramce (skan, który nic nie blokuje, to skan, którego nikt nie czyta) — jeśli szumi, zawężać `severity`. Ten sam kształt raport+bramka powtarza się w cotygodniowych skanach obrazu i obrazu Postgresa
- Nazwa obrazu ma **jedno** źródło: krok `Read version and image owner` wypluwa `owner`
  (`github.repository_owner` zmałolitrowany — GHCR wymaga małych liter, a organizacja nazywa się
  `NextStepProDev`), z którego korzystają i `metadata-action`, i wszystkie `image-ref` Trivy'ego.
  Wcześniej stał tam wpisany na sztywno literał w 8 miejscach — dwie pisownie jednej nazwy, zgodne
  wyłącznie przez przypadek, do pierwszej zmiany nazwy organizacji albo forka
- Oba workflow mają **własny plik na liście `paths`** — bez tego PR ruszający wyłącznie CI nie
  odpalał CI i wjeżdżał na main nieprzetestowany, a dziś przez te pliki przechodzi artefakt wdrożeniowy
- ⚠️ Każdy `upload-sarif` ma `always() && hashFiles('…') != ''`, nie samo `always()`. Gołe `always()`
  obejmuje też przypadek, w którym skan **w ogóle nie ruszył**, bo padł wcześniejszy krok joba —
  wtedy upload kończy się „Path does not exist" i **ten** błąd trafia do adnotacji przebiegu,
  przykrywając prawdziwą przyczynę. Zdarzyło się w bliźniaczym projekcie: build obrazu padł na
  zerwanym połączeniu z `auth.docker.io`, a jedyny widoczny komunikat mówił o brakującym SARIF-ie.
  Strażnik nazywa **plik tego joba** (skan Postgresa ma własny). `upload-artifact` tej wady nie ma —
  przy braku plików domyślnie tylko ostrzega
- `deploy.yml`: ręczny trigger → SSH → `docker compose pull && up -d`. **Przed** `pull` kasuje stare obrazy aplikacji (od 31.10.2026 — wcześniej każdy deploy zostawiał swój obraz na dysku serwera i do wersji 0.5.35 uzbierało się ich 22 GB). Przed, nie po: pull przerwany pełnym dyskiem kończy deploy na czerwono, zanim jakiekolwiek późniejsze sprzątanie by ruszyło (tak padło anovastudio przy 99%). Zostaje to, czego używa kontener, plus **dwa najnowsze obrazy na repozytorium** — bieżący i poprzedni do szybkiego powrotu — liczone po ID, nie po tagu (`main` i `0.5.35` mogą być tym samym obrazem), i **sortowane jawnie po dacie utworzenia** — serwer ma magazyn obrazów containerd, który kolejności nie obiecuje, a bez sortowania „trzeci” mógłby być najnowszy. Z nowym pullem to najwyżej trzy na dysku. `alpine` (backup) i `postgres:17` (rollback po migracji na 18) są poza zasięgiem. Sprzątanie nigdy nie wywala deployu. Odwrotnie `pull` i `up -d`: mają `|| exit 1`, bo skrypt SSH nie ma `set -e` (`appleboy/ssh-action` v1.2.5 nie ma już `script_stop`), więc krok zwraca wynik **ostatniej** komendy — nieudany pull zostawiał stare kontenery, a deploy świecił na zielono. Z tego samego powodu „Verify deployment health" sprawdza najpierw, że oba kontenery chodzą na **obrazie, który wdrażany tag wskazuje teraz**: stary backend też jest `healthy`. Porównuje **ID obrazu** kontenera z ID obrazu `repozytorium:VERSION`, nie sam tag (od 01.11.2026) — tag się przesuwa (`main`, albo wersja przebudowana bez bumpu `VERSION`), a kontener zostawiony na wczorajszym obrazie dalej pokazuje tę samą nazwę. Repozytorium bierze z kontenera, więc idzie za `GHCR_OWNER` z `.env` tak samo jak compose. Wersja trafia do obu kroków SSH przez `env:`/`envs:`, nie wklejona w skrypt
- **Zmiana `nginx.conf` nie zawsze wchodzi przez `nginx -s reload`** (23.12.2026): niektórych zmian (np. innego klucza strefy `limit_req`) nginx nie przyjmuje w locie i po cichu zostaje przy starych zasadach. Deploy szuka więc nowego procesu roboczego, a gdy go nie ma, restartuje kontener z nginx.
- **Obce nazwy hosta zamyka nginx na 443** (22.12.2026, jak w mocny-grzbiet, enjoytheride, abcwspinania i anovastudio): blok `default_server` w `fire-academy-frontend/nginx.conf` odpowiada 444 każdemu, kto pyta o inną nazwę niż nasza (skaner na gołym IP, cudza domena wskazana na nas) — wcześniej blok strony miał `_` i serwował całą stronę każdemu. **Port 80 celowo zostaje z `_`**: healthcheck frontendu w `fire-academy-hub/docker-compose.prod.yml` pyta `http://127.0.0.1/`, a tam i tak jest tylko przekierowanie na naszą domenę.
- `cloudflare-ips.yml`: co poniedziałek (05:00 UTC) porównuje `set_real_ip_from` w `nginx.conf` z listami Cloudflare. Niczego nie zmienia; co zrobić z czerwonym przebiegiem — punkt „Zapora originu” wyżej

### Zmienne środowiskowe (`.env`)
`POSTGRES_DB/USER/PASSWORD`, `MAIL_HOST/PORT/USERNAME/PASSWORD`, `JWT_SECRET`, `GHCR_OWNER`, `VERSION`, `ADMIN_EMAIL`
Opcjonalne: `ADMIN_HIDDEN_EMAILS` (CSV — konta techniczne/deweloperskie z adminem do testów, **ukryte na liście użytkowników** w panelu, filtr w SQL `AdminEmailConfig.isHiddenEmail`); profil `oauth2`: `OAUTH2_GOOGLE_CLIENT_ID/SECRET`

---

## Logi serwera (journald)

Wszystkie kontenery piszą do dziennika systemowego, więc logi przeżywają deploy. Limit rozmiaru i wieku ustawia się **raz na serwerze** (nie w compose), także po postawieniu nowej maszyny:

```bash
sudo mkdir -p /etc/systemd/journald.conf.d
printf '[Journal]\nStorage=persistent\nSystemMaxUse=500M\nMaxRetentionSec=30day\nMaxFileSec=1day\n' | sudo tee /etc/systemd/journald.conf.d/app-logs.conf
sudo systemctl restart systemd-journald
journalctl --disk-usage
```

Czytanie błędów z ostatnich dwóch dni, także sprzed deployu:

```bash
sudo journalctl CONTAINER_NAME=fa-backend-prod --since "2 days ago" | grep -A 20 ERROR
```

⚠️ Limit dotyczy całego dziennika serwera, nie tylko aplikacji. Ubuntu może trzymać drugą kopię w `/var/log/syslog` (rsyslog); jej rotację ustawia `/etc/logrotate.d/rsyslog`.
