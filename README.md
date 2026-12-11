# Tello Mission Control Hub

Projecte del **Mòdul 0490 · Programació de serveis i processos**.

Servidor Central Broker i aplicació client en **Kotlin** que coordinen l'accés concurrent
de diversos usuaris a un únic dron **DJI Tello** (o al seu simulador UDP local):

- **Cua FIFO de torns** amb corrutines, `Mutex` i token de sessió `UUID` de 60 s.
- **Canal segur TCP/TLS** (`SSLServerSocket` / `SSLSocket`) per a l'autenticació i les ordres.
- **UDP 8889** per enviar ordres al dron i **UDP 8890** per rebre'n la telemetria.
- **Telemetria en temps real** per a tots els clients amb `SharedFlow`.
- **Watchdog** que aterra el dron si es perd la comunicació o queda sense pilot.
- **Auto-detecció** del Tello real a `192.168.10.1`; si no hi és, el broker llança
  el **simulador** com a procés fill amb `ProcessBuilder`.
- **API REST** (`HttpServer`) dissenyada primer en **OpenAPI** (`api/openapi.yaml`).
- **Contrasenyes** amb SHA-256 + sal aleatòria per usuari.

## Requisits

- JDK 21 (IntelliJ IDEA el pot descarregar automàticament).
- No cal instal·lar Gradle: el projecte inclou el *wrapper* (`gradlew`).
- Per volar amb el dron real: l'ordinador connectat a la Wi-Fi `TELLO-XXXXXX`.

## Execució ràpida

Obre tres terminals a l'arrel del projecte (a Windows fes servir `gradlew.bat`).
A Windows, executa primer `chcp 65001` a cada terminal perquè els accents es vegin bé.

```bash
# 1. Servidor broker (auto-detecta el dron; si no el troba, arrenca el simulador)
./gradlew run --console=plain

# 2 i 3. Dos clients (o més)
./gradlew runClient --console=plain
./gradlew runClient --console=plain
```

Usuaris de demostració (es creen la primera vegada a `data/users.db`):

| Usuari | Contrasenya |
|---|---|
| `pilot1` | `tello1234` |
| `pilot2` | `tello1234` |
| `pilot3` | `tello1234` |

Exemple de sessió al client:

```text
Usuari: pilot1
Contrasenya: tello1234
demanar          -> rep el token i 60 s de control
takeoff
up 50
cw 90
land
alliberar        -> el torn passa al següent de la cua
```

API REST de supervisió (navegador o `curl`):

- <http://localhost:8080/api/v1/queue>
- <http://localhost:8080/api/v1/history>
- <http://localhost:8080/api/v1/telemetry>
- <http://localhost:8080/api/v1/status>
- <http://localhost:8080/api/v1/openapi.yaml>

## Clients des d'un altre ordinador

1. Arrenca el servidor. Al log apareix la línia
   `Certificat vàlid per a: localhost, 127.0.0.1, <nom>, 192.168.x.x`.
2. Copia el fitxer `data/tls/client-truststore.p12` de l'ordinador del servidor a la
   carpeta `data/tls/` del projecte a l'altre ordinador.
3. A l'altre ordinador, connecta't amb una de les IP de la llista:
   `./gradlew runClient --console=plain --args="--host 192.168.x.x"`
4. Si Windows pregunta si Java pot fer servir la xarxa, permet-ho a l'ordinador del servidor.

Si la IP del servidor canvia (per exemple, en connectar-se a la Wi-Fi del Tello), el
certificat es regenera sol i cal tornar a copiar `client-truststore.p12`. També es poden
afegir noms fixos amb `--tls-names nom1,192.168.1.50`.

## Opcions del servidor

| Opció | Per defecte | Descripció |
|---|---|---|
| `--mode real\|sim` | auto | Força un mode i se salta l'auto-detecció |
| `--tls-port` | 9443 | Port TCP/TLS dels clients |
| `--http-port` | 8080 | Port de l'API REST |
| `--ttl` | 60 | Segons de cada torn de vol |
| `--tls-names` | | Noms o IP extra per al certificat TLS |
| `--add-user <u> <p>` | | Afegeix un usuari i surt |

Exemple: `./gradlew run --console=plain --args="--mode sim --ttl 30"`

Consola del servidor: `status`, `users`, `quit`.

## Proves

```bash
./gradlew test
```

Inclou proves del protocol, la telemetria, la seguretat (SHA-256 + sal), la cua de torns
(FIFO, caducitat del token, concurrència amb 50 corrutines) i una prova d'integració
UDP contra el simulador.

## Estructura

```
api/openapi.yaml                 Contracte API-First
docs/DOCUMENT_TECNIC.md          Document tècnic (arquitectura, protocols, decisions, manual)
src/main/kotlin/cat/inslaferreria/tello/
├── common/      Protocol TCP, model de telemetria i registre
├── server/      Broker: detecció, ProcessBuilder, UDP, torns, watchdog, sessions TLS
├── security/    SHA-256 + sal, fitxer d'usuaris, configuració TLS
├── api/         Servidor HTTP i JSON
├── client/      Aplicació client de consola
└── simulator/   Simulador UDP del Tello
```

## Flux de treball Git

- `main`: versions estables.
- `develop`: integració.
- `feature/*`: una branca per funcionalitat, integrada a `develop` amb Pull Request.

## Avís de seguretat

Amb el dron real, vola en un espai obert, sense persones a prop i amb el dron sempre a la vista.
