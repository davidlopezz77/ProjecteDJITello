# Tello Mission Control Hub · Document tècnic

Mòdul 0490 · Programació de serveis i processos

## 1. Arquitectura general

El sistema té tres elements: el **Servidor Central Broker**, el **dron** (real o simulat) i
les **aplicacions client**. El broker és un únic procés JVM que integra tots els serveis.

```mermaid
flowchart LR
    subgraph Clients
        C1[Client 1<br/>pilot]
        C2[Client 2<br/>observador]
        C3[Client N<br/>observador]
    end
    subgraph Broker["Servidor Central Broker (JVM)"]
        TLS[TcpBrokerServer<br/>SSLServerSocket :9443]
        TM[TurnManager<br/>Mutex + cua FIFO + UUID]
        WD[Watchdog]
        DL[DroneLink<br/>UDP 8889]
        TR[TelemetryReceiver<br/>UDP 8890 + SharedFlow]
        HIST[CommandHistory]
        HTTP[HttpApiServer :8080]
    end
    D[(DJI Tello 192.168.10.1<br/>o simulador 127.0.0.1)]
    SUP[Navegador / curl]

    C1 & C2 & C3 <-->|TCP + TLS| TLS
    TLS --> TM
    TLS --> DL
    DL -->|ordres UDP 8889| D
    D -->|telemetria UDP 8890| TR
    TR -->|SharedFlow| TLS
    WD --> DL
    WD --> TM
    TLS --> HIST
    HTTP --> TM & TR & HIST
    SUP -->|HTTP GET JSON| HTTP
```

| Component | Fitxer | RA |
|---|---|---|
| Auto-detecció del dron | `server/DeviceDetector.kt` | RA1 |
| Simulador com a procés fill | `server/SimulatorProcess.kt`, `simulator/*` | RA1 |
| Cua de torns, token i temporitzador | `server/TurnManager.kt` | RA2, RA5 |
| Watchdog | `server/Watchdog.kt` | RA2 |
| Telemetria amb SharedFlow | `server/TelemetryReceiver.kt` | RA2, RA3 |
| Ordres UDP al dron | `server/DroneLink.kt` | RA3 |
| Servidor TCP/TLS i sessions | `server/TcpBrokerServer.kt`, `server/ClientSession.kt` | RA3, RA5 |
| API REST | `api/HttpApiServer.kt`, `api/openapi.yaml` | RA4 |
| Contrasenyes i TLS | `security/*` | RA5 |

## 2. Processos (RA1)

```mermaid
sequenceDiagram
    participant B as Broker (JVM pare)
    participant T as 192.168.10.1:8889
    participant S as Simulador (JVM fill)
    B->>T: "command" (timeout 1,5 s)
    alt Respon "ok"
        Note over B: MODE REAL
    else Timeout / xarxa inaccessible
        Note over B: MODE SIMULACIÓ
        B->>S: ProcessBuilder(java -cp ... TelloSimulatorKt)
        S-->>B: stdout "SIMULATOR_READY" (llegit per una corrutina)
    end
    Note over B: ... funcionament normal ...
    B->>B: quit o Ctrl+C → shutdown hook
    B->>S: destroy() + waitFor(3 s), si cal destroyForcibly()
```

Decisions:

- El fill es llança amb el **mateix `java`** (`java.home`) i el **mateix classpath** que el
  pare, així funciona igual des de Gradle, IntelliJ o un jar.
- `redirectErrorStream(true)` uneix stderr i stdout en un sol flux, i una corrutina a
  `Dispatchers.IO` el llegeix sense parar. Si ningú buidés la canonada, el buffer del
  sistema s'ompliria i el fill es quedaria bloquejat.
- L'stdin del fill es tanca de seguida perquè no el necessita.
- El **shutdown hook** de la JVM crida `BrokerServer.stop()`: aterra el dron si vola,
  revoca els torns, tanca els sockets i atura el fill i els seus descendents
  (`descendants()`), primer amb `destroy()` i després amb `destroyForcibly()`. Així no
  queden processos zombi. `stop()` és idempotent (`AtomicBoolean`).
- `keytool` també es llança amb `ProcessBuilder` per generar el certificat TLS la primera vegada.

## 3. Concurrència amb corrutines (RA2)

```mermaid
flowchart TB
    subgraph scope["CoroutineScope(SupervisorJob)"]
        A[accept loop<br/>Dispatchers.IO]
        S1[ClientSession 1]
        S2[ClientSession 2]
        R[TelemetryReceiver<br/>bucle UDP 8890]
        W[Watchdog<br/>cada 1 s]
        T[Temporitzador del torn<br/>delay 60 s]
        P[Lector stdout del simulador]
    end
    A -->|launch| S1 & S2
    R -->|tryEmit| SF((SharedFlow<br/>replay=1<br/>DROP_OLDEST))
    SF -->|collect + conflate| S1 & S2
    S1 & S2 -->|requestControl / checkToken| M{{Mutex del TurnManager}}
    T -->|expire| M
    W -->|currentPilot| SNAP((StateFlow<br/>QueueSnapshot))
    M -->|publish| SNAP
```

- **Exclusió mútua de la cua**: tot l'estat del `TurnManager` (pilot actual + `ArrayDeque`
  d'esperes) només es modifica dins de `mutex.withLock { }`. `Mutex` suspèn en lloc de
  bloquejar el fil, cosa important perquè moltes sessions comparteixen pocs fils.
- **Espera asíncrona**: qui demana el torn amb el dron ocupat rep un `CompletableDeferred<Grant>`.
  La sessió llança una corrutina que fa `await()` i, mentrestant, continua atenent
  `STATUS`, `PING` o `QUIT`. Quan el pilot allibera o caduca, el gestor completa el
  `Deferred` del primer de la cua (FIFO).
- **Temporitzador de 60 s**: en concedir el torn es llança `delay(ttl)` + `expire(token)`.
  `expire` comprova que el token encara sigui el vigent, així una caducitat endarrerida
  no pot revocar un torn nou.
- **Telemetria**: un únic receptor emet a un `MutableSharedFlow(replay = 1,
  extraBufferCapacity = 64, DROP_OLDEST)`. `tryEmit` no bloqueja mai el receptor encara
  que un client sigui lent. Cada sessió fa `conflate()` i envia com a màxim una captura per segon.
- **Estat de la cua sense bloquejos**: després de cada canvi es publica una
  `QueueSnapshot` immutable en un `StateFlow`. L'API REST i el watchdog la llegeixen
  sense agafar el `Mutex`.
- **Ordres al dron**: `DroneLink` té el seu propi `Mutex` perquè les ordres del pilot,
  del watchdog i de l'aturada no barregin respostes UDP.
- **Escriptures al socket**: cada sessió té un `Channel<String>` i una sola corrutina
  escriptora, així les línies de telemetria, cua i respostes no s'entrellacen.
- **Watchdog**: cada segon comprova (1) si fa més de 5 s que no arriba telemetria
  amb el dron en vol, (2) si la telemetria diu que ja és a terra i (3) si el dron vola
  sense pilot durant 10 s. En els casos 1 i 3 envia `land` i ho registra a l'historial.
- **Manteniment de vol**: el Tello aterra sol si passa 15 s sense ordres. Mentre vola,
  la corrutina `DroneKeepAlive` envia `command` (no mou el dron) si fa més de 10 s que no s'ha enviat res,
  i el dron es queda suspès fins que el pilot actua. Si no hi ha pilot, el watchdog
  l'aterra igualment als 10 s.
- **Sessions mortes**: el client envia `PING` cada 15 s. Si el servidor no rep res en
  45 s, tanca la sessió i el torn s'allibera (`DISCONNECTED`).

## 4. Protocols de comunicació (RA3)

| Segment | Protocol | Port | Contingut |
|---|---|---|---|
| Client ↔ Servidor | TCP + TLS 1.3/1.2 | 9443 | Autenticació, ordres, cua, telemetria |
| Servidor → Dron | UDP | 8889 | Ordres del SDK 2.0 (`command`, `takeoff`...) |
| Dron → Servidor | UDP | 8890 | Telemetria `pitch:..;h:..;bat:..;` (~10 Hz) |
| Supervisió → Servidor | HTTP | 8080 | API REST JSON (només lectura) |

### 4.1 Protocol TCP (text, una línia per missatge, UTF-8)

| Direcció | Missatge | Significat |
|---|---|---|
| S→C | `WELCOME TelloHub/1.0;MODE:SIMULATION` | Salutació i mode |
| C→S | `LOGIN <usuari> <contrasenya>` | Autenticació (màx. 3 intents) |
| S→C | `AUTH_OK <usuari>` / `AUTH_FAIL <motiu>` | Resultat |
| C→S | `REQUEST` | Entra a la cua FIFO |
| S→C | `QUEUED POSITION:<n>` | En espera (rol observador) |
| S→C | `GRANTED TOKEN:<uuid>;TTL:60` | Torn concedit (rol pilot) |
| C→S | `COMMAND:<ordre>;TOKEN:<uuid>` | Ordre de vol |
| S→C | `RESULT:<ordre>;STATUS:OK;RESPONSE:<r>` | Ordre executada pel dron |
| S→C | `REJECTED:<ordre>;REASON:<motiu>` | Ordre rebutjada |
| C→S | `RELEASE;TOKEN:<uuid>` | Allibera el torn |
| S→C | `REVOKED REASON:EXPIRED\|RELEASED\|DISCONNECTED\|SHUTDOWN` | Pèrdua del torn |
| S→C | `QUEUE PILOT:<u>;WAITING:<u1,u2>;REMAINING:<s>` | Canvi de cua (difusió) |
| S→C | `TELEMETRY bat=..;h=..;templ=..;temph=..;speed=..;yaw=..` | Telemetria (1/s) |
| C→S | `STATUS`, `TELEMETRY ON\|OFF`, `PING`, `QUIT` | Utilitats |

```mermaid
sequenceDiagram
    participant A as Client A
    participant B as Client B
    participant S as Broker
    participant D as Dron
    A->>S: LOGIN pilot1 ****
    S-->>A: AUTH_OK pilot1
    A->>S: REQUEST
    S-->>A: GRANTED TOKEN:7f3e...;TTL:60
    B->>S: REQUEST
    S-->>B: QUEUED POSITION:1
    A->>S: COMMAND:takeoff;TOKEN:7f3e...
    S->>S: checkToken() amb el Mutex
    S->>D: takeoff (UDP 8889)
    D-->>S: ok
    S-->>A: RESULT:takeoff;STATUS:OK;RESPONSE:ok
    B->>S: COMMAND:land;TOKEN:7f3e...
    S-->>B: REJECTED:land;REASON:el token pertany a una altra sessió
    Note over S: 60 s o RELEASE
    S-->>A: REVOKED REASON:EXPIRED
    S-->>B: GRANTED TOKEN:c91a...;TTL:60
```

### 4.2 Protocol UDP amb el Tello (SDK 2.0)

- El broker envia `command` per activar el mode SDK i, després, les ordres de vol.
  Totes surten del mateix port local (9000), igual que l'exemple oficial `Tello3.py`,
  perquè el Tello respon pel mateix canal que va iniciar la sessió SDK.
- Abans d'enlairar-se, el broker comprova que la bateria sigui com a mínim del 15 %.
  Cada ordre espera la resposta (`ok`, `error ...` o un valor) amb un temps d'espera
  segons el tipus: 20 s per enlairar o aterrar, 15 s per als moviments i 5 s per a les consultes.
- Abans de cada ordre es descarten les respostes endarrerides d'ordres anteriors.
- La telemetria arriba sola al port 8890 de l'equip que ha enviat `command`.
- Les ordres `command`, `wifi` i `ap` no es poden enviar des dels clients.
- El simulador reprodueix aquest comportament: valida els rangs, respon quan acaba
  el moviment, descarrega la bateria i aterra sol als 15 s sense ordres.

## 5. API REST · enfocament API-First (RA4)

El contracte es va escriure primer a `api/openapi.yaml` (OpenAPI 3.0.3) i després es va
implementar `HttpApiServer` amb `com.sun.net.httpserver.HttpServer` sobre HTTP pla.
El fitxer s'empaqueta al jar i es pot consultar a `GET /api/v1/openapi.yaml`.
Es pot obrir a <https://editor.swagger.io> per veure'l gràficament.

| Endpoint | Resposta |
|---|---|
| `GET /api/v1/queue` | `{pilot: {username, clientId, grantedAt, expiresAt, remainingSeconds} \| null, waiting: [...], size}` |
| `GET /api/v1/history?limit=N` | `{total, entries: [{id, timestamp, username, clientId, command, status, detail}]}` |
| `GET /api/v1/telemetry` | `{timestamp, battery, height, tof, temperature{low,high}, speed{x,y,z,total}, attitude, ...}` (404 si encara no n'hi ha) |
| `GET /api/v1/status` | Mode, clients connectats, pilot, mida de la cua |

Altres mètodes retornen `405` i les rutes desconegudes `404`, sempre amb el cos `{status, error}`.

## 6. Seguretat (RA5)

- **Credencials en repòs**: `data/users.db` guarda `usuari:sal:hash`. La sal té 16 bytes
  de `SecureRandom` per usuari i el hash és `SHA-256(sal || contrasenya)`, en Base64.
  La comparació es fa en temps constant (`MessageDigest.isEqual`). Si l'usuari no existeix
  es calcula igualment un hash, perquè el temps de resposta no reveli quins usuaris hi ha.
- **Confidencialitat en xarxa**: tot el trànsit TCP passa per `SSLServerSocket`/`SSLSocket`
  amb TLS 1.3 o 1.2. La primera execució genera amb `keytool` un certificat RSA 2048
  autosignat i exporta el certificat públic a `client-truststore.p12`. El certificat
  inclou `localhost`, `127.0.0.1`, el nom de l'equip i totes les seves IPv4, de manera
  que els clients es poden connectar des d'altres ordinadors de la xarxa. Si les IP
  canvien, el certificat es regenera. El client verifica el certificat i el nom de
  l'amfitrió (`endpointIdentificationAlgorithm = HTTPS`).
- **Token de sessió**: `UUID.randomUUID()` (122 bits aleatoris) generat pel servidor en
  concedir el torn. `checkToken` exigeix que el token (1) hi sigui, (2) coincideixi amb el
  vigent, (3) pertanyi a la mateixa sessió TCP i (4) no hagi caducat. Si no, l'ordre es
  rebutja i queda registrada com a `REJECTED`.
- **Límits**: 3 intents d'inici de sessió per connexió, validació de format i rangs de
  cada ordre abans d'enviar-la al dron i temps d'espera al *handshake* i a la inactivitat.
- La contrasenya dels magatzems de claus es pot canviar amb la variable `TELLO_KEYSTORE_PASSWORD`.

## 7. Manual d'instal·lació i proves

### Instal·lació

1. Instal·la JDK 21 (o deixa que IntelliJ el descarregui: *File → Project Structure → SDK*).
2. Clona el repositori i obre la carpeta amb IntelliJ IDEA (*Open* → importa Gradle).
3. Compila i passa les proves: `./gradlew build` (`gradlew.bat build` a Windows).

### Arrencada

| Pas | Ordre |
|---|---|
| Servidor | `./gradlew run --console=plain` |
| Client (un per terminal) | `./gradlew runClient --console=plain` |
| Simulador sol (opcional) | `./gradlew runSimulator` |
| Afegir un usuari | `./gradlew run --args="--add-user maria secret123"` |

Per volar el dron real, connecta l'ordinador a la Wi-Fi del Tello abans d'arrencar el servidor.

### Guió de la demostració (5 min)

1. Arrenca el servidor sense dron: es veu `MODE SIMULACIÓ` i el PID del simulador.
2. Obre dos clients (`pilot1` i `pilot2`) i fes `demanar` a tots dos: el primer rep el
   token i el segon queda en cua (`QUEUED POSITION:1`).
3. `pilot1`: `takeoff`, `up 50`, `cw 90`. `pilot2` veu la telemetria en directe.
4. `pilot2` prova `land`: el servidor la rebutja perquè no té el torn.
5. Espera els 60 s (o fes `alliberar`): `pilot1` rep `REVOKED` i `pilot2` rep `GRANTED`.
6. Obre <http://localhost:8080/api/v1/queue> i `/history` per mostrar l'API.
7. Tanca el client pilot amb el dron en vol: el watchdog l'aterra als 10 s.
8. Escriu `quit` al servidor: s'atura el simulador i no queda cap procés.

### Proves automàtiques (`./gradlew test`)

| Classe | Què comprova |
|---|---|
| `TurnManagerTest` | FIFO, nou token en alliberar, caducitat, desconnexió i 50 peticions concurrents |
| `SecurityTest` | Sal diferent per a la mateixa contrasenya, verificació i fitxer sense text pla |
| `ProtocolTest` | Format de les ordres `COMMAND:..;TOKEN:..` i validació de rangs |
| `TelemetryTest` | Anàlisi de la cadena d'estat del Tello |
| `SimulatorTest` | Regles del simulador i integració UDP `DroneLink` ↔ simulador ↔ `TelemetryReceiver` |
| `JsonTest` | Serialització JSON de l'API |
