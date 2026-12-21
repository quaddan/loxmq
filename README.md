<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

[![CI](https://github.com/quaddan/loxmq/actions/workflows/ci.yml/badge.svg)](https://github.com/quaddan/loxmq/actions/workflows/ci.yml)
[![Docker Pulls](https://img.shields.io/docker/pulls/quaddan/loxmq)](https://hub.docker.com/r/quaddan/loxmq)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)
[![MQTT](https://img.shields.io/badge/MQTT-v5-660066.svg)](https://docs.oasis-open.org/mqtt/mqtt/v5.0/mqtt-v5.0.html)

# Production-grade bridge between a Loxone Miniserver and an MQTT v5 broker.

Designed to easily connect a Loxone Miniserver to Home Assistant or any other
MQTT consumer.

1. Decodes Loxone Miniserver states in real time.
2. Republishes them on an MQTT v5 broker.
3. Routes inbound MQTT commands back to the Miniserver.
4. Exposes a **responsive** web admin interface:
    - Dashboard — the connection to the Miniserver and to the broker, at a glance.
    - Live states, filterable by room, category and name.
    - Commands — send a command to any Loxone control.
    - Users and groups administration.
    - Schedules.
    - Application logs, followed live.
    - Miniserver diagnostic commands.
    - SD card health and firmware checks — on demand.

Shipped as **one native executable**: nothing else to install, ready in under
a second.

---

## Professional-grade — because it runs the place you live

Home automation is **NOT a toy**.   
When software controls the lights, heating, access and blinds of a real home, *"mostly working"* is not
good enough — it has to be there every single day, silently, the way a fuse box is.   
**`loxmq` is engineered as infrastructure**: install it once, and it just stays up.

### Built to run 24/7, unattended.

- The failures of a real house are handled on purpose: a Miniserver that
  restarts or updates, a power cut, a network cut, a broker outage, an access
  token that expires.
- A Miniserver that loses its power is noticed in about ten seconds, and
  picked up again — by itself — less than a minute after it is back.
- The bridge reconnects on its own, renews its access token before it expires,
  and tells Home Assistant, or any other tool, whether the Miniserver is
  connected.
- It holds one connection to the Miniserver and one to the broker, and leaves
  nothing open behind it.
- A transient glitch heals itself instead of becoming a 3 a.m. manual
  intervention.

### One native executable

- The production build is a **single self-contained executable**: no Java to
  install, no container required.
- It is **ready in under a second** — connection to the Miniserver included —
  and lives in **about 50–80 MB of memory**.
- It restarts in the blink of an eye and leaves your home server's resources
  to your home.
- Download it from the
  [releases page](https://github.com/quaddan/loxmq/releases) and run it as a
  service — or take the Docker image if you prefer containers.

### Security taken seriously, continuously.

- The libraries loxmq is built on are scanned regularly for known
  vulnerabilities; when one appears, the fix is developed and shipped as a
  priority.
- Passwords never live in the repository or in the program, the commands
  received over MQTT are guarded against replays, oversized messages and
  floods, and the web pages load nothing from outside loxmq.
- No surprise: the limits are written down too — see the note on access below
  and [SECURITY.md](./SECURITY.md).

### A real admin interface — not just a config file.

- A clean, multilingual web UI (FR / EN / DE), light or dark, usable on a
  phone, lets you watch Miniserver states stream in live, send commands,
  manage users and groups, edit operating-mode schedules, and read the logs —
  straight from the browser, with no Loxone Config round-trip.
- Underneath, a full REST API and Prometheus metrics are there whenever you
  want to automate or integrate.

## The result

**The dependability of an appliance, the transparency of open source, and the
comfort of a polished UI** — for the one system in your house you cannot
afford to have flaky.

---

## Why loxmq

Loxone is a proprietary home-automation system with an encrypted WebSocket
protocol that is hard to plug directly into open-source home-automation
tools. **`loxmq` bridges the gap**:

![loxmq architecture — Loxone Miniserver ↔ loxmq ↔ MQTT broker](assets/diagrams/loxmq-architecture.svg)

Both links can be encrypted, and each one reconnects by itself.

---

## The web interface

French / English / German, light or dark theme, usable on a phone:

| Page         | What you do there                                                          |
|--------------|----------------------------------------------------------------------------|
| `/`          | Dashboard: connection to the Miniserver and to the broker, health, actions |
| `/states`    | Watch the Miniserver states live, filter by room / category / name         |
| `/commands`  | Send a command to a control; pause the processing of MQTT commands         |
| `/home-assistant` | Select Loxone equipment for MQTT discovery in Home Assistant and preview its entities |
| `/schedules` | Edit the Miniserver operating-mode calendar                                |
| `/users`     | Manage Miniserver users and groups                                         |
| `/logs`      | Read the log files, follow them live, delete old ones                      |
| `/system`    | Run a Miniserver diagnostic command and read the answer                    |

Everything the web interface does is also available through a REST API.

> **Important — there is no login.** The web interface and the REST API are
> open to anyone who can reach them, and they can switch devices and manage
> users. Run `loxmq` on a trusted home network or behind a VPN / an
> authenticating reverse proxy. Never expose it directly to the internet.
> See [SECURITY.md](./SECURITY.md).

---

## Screenshots

Hosts, identifiers and names are made up: the pages are real, the installation they show is not.

**Dashboard** (`/`)

![loxmq — dashboard](assets/screenshots/dashboard.webp)

**Live states** (`/states`)

![loxmq — live states](assets/screenshots/live-states.webp)

**Commands** (`/commands`)

![loxmq — commands](assets/screenshots/commands.webp)

**Home Assistant** (`/home-assistant`)

![loxmq — Home Assistant](assets/screenshots/home-assistant.webp)

**Schedules** (`/schedules`)

![loxmq — schedules](assets/screenshots/schedules.webp)

**Users** (`/users`)

![loxmq — users](assets/screenshots/users.webp)

**Logs** (`/logs`)

![loxmq — logs](assets/screenshots/logs.webp)

**System** (`/system`)

![loxmq — system](assets/screenshots/system.webp)

---

## Quick start

You need four things in every case:

- the address and port of your Loxone Miniserver
- a Loxone user account (credentials) for `loxmq` (without Multi-Factor Authentication)
- the address and port of your MQTT broker (it must speak MQTT v5)
- the credentials of your MQTT broker

### Option 1 — The native program for Linux (recommended)

One file, nothing else to install. Download it from the
[releases page](https://github.com/quaddan/loxmq/releases), configure it and
run it — or install it as a service that starts with the machine. Step by
step: [INSTALL.md](./INSTALL.md#quick-install--prebuilt-native-binary).

### Option 2 — Docker

```bash
cp .env.example .env                 # then edit: hosts, credentials, your own app id
mkdir -p certs logs cache data config     # put your TLS certificate + key in ./certs
sudo chown 185:185 logs cache data       # writable directories for the container user
docker compose -f docker-compose.published.yml up -d
```

Details: [docker/README.md](./docker/README.md).

### Option 3 — Build it yourself

```bash
git clone https://github.com/quaddan/loxmq.git
cd loxmq
cp .env.example .env                 # then edit it
source .env
./mvnw quarkus:dev                   # development mode, http://localhost:8080/
```

You need a Java development kit; the `./mvnw` script fetches the right build
tool by itself and the build tells you if your Java version does not fit (the
required versions are declared in `pom.xml`). Docker is only needed to build
the native program and to run the integration tests. Full guide:
[INSTALL.md](./INSTALL.md).

### Passwords are stored Base64-encoded

The four secrets (Miniserver user / password, broker user / password) are
given Base64-encoded:

```bash
echo -n 'my_secret' | base64
```

This only avoids showing them in clear text — it is **not** encryption. Keep
the `.env` file private. The variable names are in
[`.env.example`](./.env.example).

---

## MQTT topics

All topics start with `iot/loxmq/<app-id>/`, where `<app-id>` is the unique
identifier you choose for your installation (`LOXONE_MINISERVER_APP_ID`).

**Published by loxmq**

| Topic                  | Content                                                     | Retained |
|------------------------|-------------------------------------------------------------|:--------:|
| `status`               | `online` / `offline` — is loxmq connected to the broker     |   yes    |
| `miniserver_status`    | is loxmq connected to the Miniserver, as JSON (see below)   |   yes    |
| `states/type_2/<uuid>` | a numeric state (one message per Loxone state)              |   yes    |
| `states/type_3/<uuid>` | a text state                                                |   yes    |
| `states/type_4`        | daytimer (schedule) states, as JSON                         |   yes    |
| `states/type_7`        | weather states, as JSON                                     |   yes    |
| `app_info`             | information about the Miniserver and the connection         |   yes    |
| `loxapp3`              | the Miniserver structure file (rooms, categories, controls) |   yes    |
| `command_response`     | the Miniserver's answer to a command                        |    no    |
| `out_of_service`       | notice that the Miniserver is restarting                    |    no    |

Numeric and text states can also be grouped into one JSON message per update
instead of one message per state (`loxone.transport.mode`).

`miniserver_status` tells whether the connection to the Miniserver is
established — published at each change, and again at each connection to the
broker:

```json
{
    "connected": true,
    "since": "2026-11-30T13:39:24+01:00"
}
```

or

```json
{
    "connected": false,
    "since": "2026-11-30T11:40:13+01:00",
    "reason": "nothing received from the Miniserver for 10.2 s (close code 1006)"
}
```

`since` is the moment of the change, in the local time of the machine that
runs loxmq, with its offset from UTC.

The Miniserver can be reached only when `status` is `online` **and**
`connected` is `true`: if loxmq itself stops abruptly, the broker sets
`status` to `offline`, and `miniserver_status` stays as it was. The FAQ shows
how to turn the two into one Home Assistant sensor.

**Read by loxmq**

| Topic     | Payload                                                                                        |
|-----------|------------------------------------------------------------------------------------------------|
| `command` | `{"uuid":"<control uuid>","command":"on"}` — sent to that control                              |
| `api`     | `{"virtual_input_text":"…","function_block":"…","input":"…","value":"…"}` — sets a block input |

Publish commands **without the retain flag**: retained commands are ignored on
purpose, otherwise they would be replayed at every reconnection.

---

## Health and API

| Address           | Purpose                                            |
|-------------------|----------------------------------------------------|
| `/q/health/ready` | "Is everything connected?" (Miniserver, broker, command topics) |
| `/q/health/live`  | "Is the program running?"                          |
| `/q/metrics`      | Counters for Prometheus                            |
| `/q/swagger-ui`   | Interactive documentation of the whole REST API    |

---

## Where it runs

- **Linux x86-64** is the main target: the native program, as a service or in
  Docker.
- **ARM** (Raspberry Pi, ARM NAS, Apple silicon): use the `:jvm` Docker image.
- **Windows / macOS**: the Java version of the program runs there too; you
  provide your own way of starting it as a service.

---

## Documentation

| Document                                                                                 | Read it when you want to…                               |
|------------------------------------------------------------------------------------------|---------------------------------------------------------|
| [INSTALL.md](./INSTALL.md)                                                               | install and start loxmq                                 |
| [docker/README.md](./docker/README.md)                                                   | run it with Docker                                      |
| [CONFIGURATION.md](./CONFIGURATION.md)                                                   | look up a setting                                       |
| [ADMIN.md](./ADMIN.md)                                                                   | use the web interface pages                             |
| [FAQ.md](./FAQ.md)                                                                       | find a quick answer                                     |
| [RUNBOOK.md](./RUNBOOK.md)                                                               | fix something that does not work                        |
| [SECURITY.md](./SECURITY.md)                                                             | understand what is protected, or report a vulnerability |
| [ARCHITECTURE.md](./ARCHITECTURE.md)                                                     | understand how it works inside                          |
| [NATIVE.md](./NATIVE.md) · [TESTS.md](./TESTS.md) · [CONTRIBUTING.md](./CONTRIBUTING.md) | build, test and contribute                              |
| [CHANGELOG.md](./CHANGELOG.md)                                                           | see what changed in each release                        |

---

## Community

- Bugs and ideas: [GitHub Issues](https://github.com/quaddan/loxmq/issues).
- Security problems: please report them privately — see
  [SECURITY.md](./SECURITY.md).
- Pull requests are welcome — see [CONTRIBUTING.md](./CONTRIBUTING.md) and the
  [code of conduct](./CODE_OF_CONDUCT.md).

## License

Apache License 2.0 — see [LICENSE](./LICENSE) and [NOTICE](./NOTICE).

`loxmq` is an independent open-source project. It is not affiliated with,
endorsed by, or sponsored by Loxone Electronics GmbH. "Loxone" and
"Miniserver" are trademarks of their respective owner.
