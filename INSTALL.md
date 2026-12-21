<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# Install & run

Two routes in: the **Quick install** just below — download a prebuilt native
binary and run it, no toolchain — or the full **build-from-source** walkthrough
(§1 onward), from a fresh clone to a supervised **production** deployment.

It covers **both** runtime forms (JVM fast-jar and native binary) and is
the **source of truth for installation and deployment**. For adjacent
topics it links out rather than repeats:

- **[NATIVE.md](./NATIVE.md)** — building and testing the native program.
- **[RUNBOOK.md](./RUNBOOK.md)** — day-2 operations and the incident playbook (once it is deployed and something is off).
- **[service/README.md](./service/README.md)** — the shipped systemd units, in reference detail.
- **[FAQ.md](./FAQ.md)** — short question-and-answer entries.

**Contents**

- **[Quick install — prebuilt native binary](#quick-install--prebuilt-native-binary)** — download & run, no build toolchain *(recommended)*

Full build-from-source walkthrough:

1. [Prerequisites](#1-prerequisites)
2. [Get the source](#2-get-the-source)
3. [Configure](#3-configure)
4. [Build and run — JVM fast-jar](#4-build-and-run--jvm-fast-jar)
5. [Build and run — native binary](#5-build-and-run--native-binary)
6. [Verify it is running](#6-verify-it-is-running)
7. [Deploy to production](#7-deploy-to-production)
8. [Deploy with Docker (published image)](#8-deploy-with-docker-published-image)
9. [First-run troubleshooting](#9-first-run-troubleshooting)

---

## Quick install — prebuilt native binary

**The fastest route, and the recommended one on a `linux/amd64` host:** skip the
build entirely and run the native binary published with every release. No clone,
no build tools — just a reachable Miniserver + MQTT v5 broker (the
runtime prerequisites in §1). **No certificate from an authority is required** —
it runs fine over plain HTTP, with a self-signed certificate file that one
command creates (see **B** below).

### A. Download and verify

Every version tag publishes ready-to-run assets on its **GitHub Release**
(`https://github.com/quaddan/loxmq/releases`). Grab them and check the checksums:

```bash
V=1.4.0                                         # the release you want
base="https://github.com/quaddan/loxmq/releases/download/v$V"
curl -fLO "$base/loxmq-$V-linux-amd64"          # native binary, prod profile baked in
curl -fLO "$base/env.example"                   # configuration template
curl -fLO "$base/loxmq-native.service"          # systemd unit
curl -fLO "$base/SHA256SUMS.txt"                # checksums
sha256sum -c SHA256SUMS.txt --ignore-missing    # must print "OK" for each file
chmod +x "loxmq-$V-linux-amd64"
```

> **No native ARM binary is published** (the runner is compiled per-architecture
> on an x86-64 builder). On ARM, use `loxmq-$V-jvm.zip` → §4, or the Docker
> `:jvm` image → §8.

### B. Configure

The binary has the **prod profile baked in**: nothing site-specific is compiled
in — every setting comes from **environment variables**. Copy `env.example`,
then fill in your values. The authoritative key list is **§7.4**; the essentials:

```properties
# Where the gear lives — overrides the *.example.com defaults baked into prod:
MINISERVER_HOST=192.168.0.12
MINISERVER_PORT=443
MQTT_BROKER_HOST=broker.lan
MQTT_BROKER_PORT=8883
# Credentials — Base64-wrapped  (printf '%s' 'value' | base64):
LOXONE_MINISERVER_AUTH_USER=…
LOXONE_MINISERVER_AUTH_PASSWORD=…
LOXONE_TRANSPORT_SECURITY_CREDENTIALS_USER=…
LOXONE_TRANSPORT_SECURITY_CREDENTIALS_PASSWORD=…
```

**The program needs a certificate file to start — even for plain HTTP.** At
start-up it reads `fullchain.pem` and `privkey.pem` in the certificate
directory (`LOXONE_CERT_DIR`, default `/opt/loxmq/certs`). If one of them is
missing or unreadable, it stops with *"cannot read the key/certificate files"*.
You do not need a certificate from an authority: a self-signed pair is enough.

```bash
mkdir -p certs
openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -subj "/CN=$(hostname)" \
        -keyout certs/privkey.pem -out certs/fullchain.pem
```

Then tell loxmq where the pair is, in your env file:

```properties
# The folder created above (relative to the folder you start loxmq from)
LOXONE_CERT_DIR=./certs
```

With that, loxmq serves **HTTPS on 8443** and redirects plain HTTP to it. **To
use plain HTTP instead** — the intended posture on a trusted LAN / VPN (there is
no login — see [SECURITY.md](./SECURITY.md)) — add these two lines:

```properties
# Serve HTTP on 8080, without redirecting to HTTPS
QUARKUS_HTTP_INSECURE_REQUESTS=enabled
# Left empty: the HTTPS port is not opened
QUARKUS_HTTP_TLS_CONFIGURATION_NAME=
```

LoxMQ then listens on **http://&lt;host&gt;:8080/** only.

> **Write comments on their own lines.** When the file is read by systemd
> (`/etc/loxmq/env`), everything after `=` is the value — a `#` and what
> follows included.

For a real certificate, and for the owner and permissions the service needs,
see **§7.3**.

### C. Run — or install as a service

For a one-off foreground run, load the env file and launch (with the lines
from **B** in it):

```bash
set -a ; . ./env ; set +a                       # your filled-in copy of env.example
./loxmq-$V-linux-amd64
```

For a **supervised deployment**, there is nothing new to learn: follow **§7.5**
verbatim — the *only* difference from the full §7 flow is that the binary is
**downloaded here** instead of built in §5. The systemd unit, the
`/etc/loxmq/env` file (§7.4), the TLS certs (§7.3) and the service user (§7.2)
are identical.

Then **verify it is running** with §6. Day-2 operations live in
[RUNBOOK.md](./RUNBOOK.md).

> **Updating an installation that already runs as a service?** Install the
> new program **and the service file that comes with it** — the one of
> 1.3.0 or later is required. See
> [service/README.md §8](./service/README.md#8-updating-to-a-new-version).

> **Prefer to build from source** (or need ARM)? Continue with the numbered
> walkthrough below.

---

## 1. Prerequisites

| Tool                       | Needed for                                                                                                   |
|----------------------------|--------------------------------------------------------------------------------------------------------------|
| **Java development kit**   | Building and running the Java version. The required version is declared in `pom.xml`; the build stops with a clear message if yours does not fit. |
| **`./mvnw`** (in the repo) | Building, testing, packaging. It downloads the right build tool by itself — nothing to install.              |
| **Docker**                 | *Optional* — only for building the native program (done inside a container) and for the integration tests.   |

At **runtime** (not at build time) you also need:

- A reachable **Loxone Miniserver** and a user account on it — with the
  App + Op-Modes + User-Management permissions if you intend to use the
  admin surface. The account must log in with its password alone: no
  Multi-Factor Authentication (a Miniserver in version 17.2 or later can
  require it for a user or for a group), and no pending password change.
  loxmq runs unattended and can neither enter a login code nor choose a new
  password.
- A reachable **MQTT v5 broker**. loxmq speaks MQTT **v5 only** — a broker
  limited to older MQTT versions will refuse or drop the connection.
  **[FlashMQ](https://www.flashmq.org/)** is the reference broker; Mosquitto,
  HiveMQ and EMQX also work with MQTT v5 enabled.

The build itself is **hermetic**: no environment variable, no network call
to your Miniserver or broker.

---

## 2. Get the source

```bash
git clone https://github.com/quaddan/loxmq.git
cd loxmq
```

---

## 3. Configure

### 3.1 Credentials and environment (`.env`)

```bash
cp .env.example .env
```

All four credentials are **Base64-encoded** and decoded once at startup
(at-rest obfuscation, **not** encryption). Encode each value with
`echo -n 'my_secret' | base64`, then fill `.env`:

| Variable                                         | Maps to                      | Meaning                                |
|--------------------------------------------------|------------------------------|----------------------------------------|
| `LOXONE_MINISERVER_AUTH_USER`                    | Miniserver user (Base64)     | Loxone account the bridge logs in with |
| `LOXONE_MINISERVER_AUTH_PASSWORD`                | Miniserver password (Base64) | password for the account above         |
| `LOXONE_TRANSPORT_SECURITY_CREDENTIALS_USER`     | MQTT user (Base64)           | broker username for PUBLISH/SUBSCRIBE  |
| `LOXONE_TRANSPORT_SECURITY_CREDENTIALS_PASSWORD` | MQTT password (Base64)       | broker password                        |
| `MINISERVER_HOST` / `MINISERVER_PORT`            | host / port                  | override the neutral YAML defaults     |
| `MQTT_BROKER_HOST` / `MQTT_BROKER_PORT`          | host / port                  | override the neutral YAML defaults     |
| `QUARKUS_PROFILE`                                | active profile               | `dev` / `staging` / `prod` (optional; Java version — see 3.2) |

For a **dev-mode** run, load it into your shell first: `source .env`. In
production the same keys live in `/etc/loxmq/env` (see [§7](#7-deploy-to-production)).

> **Never commit `.env`** — it is gitignored. The committed `.env.example`
> is a template only and must contain no real value.

### 3.2 Profiles

| Profile   | Activation                      | Behaviour                                                          |
|-----------|---------------------------------|-------------------------------------------------------------------|
| `dev`     | `./mvnw quarkus:dev` (implicit) | plain HTTP on `:8080`, verbose logs, Swagger UI open, live-reload |
| `staging` | `-Dquarkus.profile=staging`     | HTTPS on `:8443`, plain `:8080` redirects to it, Swagger UI open  |
| `prod`    | `-Dquarkus.profile=prod`        | the same as `staging`, with its own app id and name               |
| `test`    | auto (`./mvnw test`)            | Mosquitto mock + fake Miniserver                                  |

> `staging` and `prod` expect TLS certificates under `/opt/loxmq/certs/`
> (see [§7.3](#73-tls-certificates)), which only exist on a deployment
> host. For any **local** run, use `-Dquarkus.profile=dev`.

> **The profile is chosen at start for the Java version only.** A native
> program keeps the settings of the profile it was **built** with (§5.1),
> whatever is given at start; the published binary is built with `prod`.

### 3.3 Essential configuration knobs

Defaults live in `src/main/resources/application.yaml`. Any knob is
overridable by an environment variable (Quarkus/SmallRye `UPPER_SNAKE_CASE`)
or by `-Dkey=value` on the command line.

| Knob (`application.yaml`)               | Default                  | Override                     | Meaning                                                            |
|----------------------------------------|--------------------------|------------------------------|--------------------------------------------------------------------|
| `loxone.miniserver.connection.host`    | `miniserver.example.com` | `MINISERVER_HOST`            | Miniserver hostname / IP                                           |
| `loxone.miniserver.connection.port`    | `443`                    | `MINISERVER_PORT`            | Miniserver TCP port                                               |
| `loxone.miniserver.connection.secure`  | `true`                   | —                            | prefer wss/https (auto-downgrades from `httpsStatus`; see README) |
| `loxone.transport.connection.host`     | `broker.example.com`     | `MQTT_BROKER_HOST`           | MQTT broker hostname / IP                                         |
| `loxone.transport.connection.port`     | `8083` (prod: `8084` wss)| `MQTT_BROKER_PORT`           | MQTT broker TCP port                                              |
| `loxone.transport.connection.secure`   | `true`                   | —                            | TLS to the broker (ws → wss)                                      |
| `loxone.transport.mode`                | `SINGLE`                 | —                            | `SINGLE` (one publish per state) or `BATCH` (aggregated JSON)     |
| `loxone.transport.topics.root`         | `iot/loxmq`              | —                            | MQTT topic root (`<root>/<app.id>/…`)                            |
| `loxone.transport.topics.qos`          | `2`                      | —                            | MQTT QoS for published states                                    |
| `loxone.boot.auto-start`               | `true`                   | `LOXONE_BOOT_AUTO_START`     | chain bootstrap → connect → transport at boot                    |
| `loxone.miniserver.connection.ws.lost-after-silence`       | `PT10S` | — | nothing received from the Miniserver for this long (power cut, cable) ⇒ the connection is ended and rebuilt |
| `loxone.miniserver.reconnect.out-of-service.initial-delay` | `PT30S` | — | wait after a Miniserver reboot or firmware update before the first retry |
| `loxone.miniserver.reconnect.out-of-service.retry-interval`| `PT15S` | — | gap between the following retries, until the Miniserver comes back |
| `loxone.miniserver.reconnect.max-delay`                    | `PT30S` | — | where the pause between two reconnection attempts stops growing, after any other loss |
| `loxone.transport.security.inbound-queue-capacity`         | `256`   | — | bounded inbound-command dispatch queue; overflow → `DROP-QUEUE-FULL` + metric |
| `quarkus.http.port` / `.ssl-port`      | `8080` / `8443`          | —                            | plain HTTP (dev) / HTTPS (staging, prod)                         |

See **[CONFIGURATION.md](./CONFIGURATION.md)** for the **full** knob list (every
`loxone.*` and operator-relevant `quarkus.*` property, grouped by domain).

---

## 4. Build and run — JVM fast-jar

### 4.1 Dev mode (fastest iteration)

```bash
source .env
./mvnw quarkus:dev
```

Dashboard at `http://localhost:8080/`, live-reload on, Swagger UI at `/q/swagger-ui`.

### 4.2 Package the fast-jar

```bash
./mvnw -DskipTests package
```

Artifact: `target/quarkus-app/quarkus-run.jar` (with the `app/`, `lib/`,
`quarkus/` folders beside it — keep them together).

### 4.3 Run the fast-jar

```bash
# Local smoke test (no TLS certs required):
java -Dquarkus.profile=dev -jar target/quarkus-app/quarkus-run.jar
```

Startup is ~2 s. The fast-jar is a convenient first production cutover
before switching to the native binary; in production it is launched by the
`loxmq-jvm.service` unit (see [§7](#7-deploy-to-production)).

---

## 5. Build and run — native binary

The native binary is the **reference production artifact**: it starts in less
than a second, uses ~50–80 MB RSS and is fully standalone (no JVM required).

> **Don't want to build it?** On `linux/amd64` you don't have to — the
> [**Quick install**](#quick-install--prebuilt-native-binary) at the top
> downloads the prebuilt `loxmq-<version>-linux-amd64` (prod profile baked in).
> This section is for building the binary yourself.

### 5.1 Build the native image

```bash
# Built inside a container — nothing else to install.
# ~3 min on a warm cache, ~10 min cold.
./mvnw package -Pnative -Dquarkus.profile=dev \
            -Dquarkus.native.container-build=true -DskipTests
```

Binary: `target/loxmq-1.4.0-runner` (~94 MB). See **[NATIVE.md](./NATIVE.md)**
for details.

> For a **production** image, build with `-Dquarkus.profile=prod` so the
> HTTPS/TLS wiring is baked in (build-time config). The `dev` profile above
> bakes the HTTP-only, certless wiring — right for a local run, wrong for a
> prod host.

### 5.2 Run the native binary

```bash
# Launch directly (no JVM):
./target/loxmq-1.4.0-runner -Dquarkus.profile=dev

# Smoke test without contacting a real Miniserver (no auto bootstrap):
./target/loxmq-1.4.0-runner -Dquarkus.profile=dev -Dloxone.boot.auto-start=false
```

Environment variables (`source .env`) and `-D…` properties are honoured
exactly as for the JVM run.

---

## 6. Verify it is running

With `loxone.boot.auto-start=true` (the default) the bridge chains
bootstrap → Miniserver connect → MQTT connect on its own:

```bash
curl -s http://localhost:8080/q/health/live    # process up?
curl -s http://localhost:8080/q/health/ready    # UP only when session RUNNING, broker connected AND command topics subscribed
curl -s http://localhost:8080/api/v1/state      # session.state == "RUNNING", broker.connected == true
curl -s http://localhost:8080/q/metrics         # the publish counter grows once states flow
```

Open the **dashboard** at `http://localhost:8080/` (dev). If you started
with `auto-start=false`, drive the lifecycle from the dashboard buttons or
via `POST /api/v1/bootstrap` → `/api/v1/connect` → `/api/v1/transport/connect`.

In `staging`/`prod` the UI and endpoints are served over **HTTPS on `:8443`**
(plain `:8080` redirects there).

---

## 7. Deploy to production

In production loxmq runs as a **systemd service** on a Linux host (a Proxmox
LXC in the reference setup). The native binary is the recommended artifact;
the fast-jar is a valid alternative for the first cutover.

The two unit files **are shipped** in this repo under
[`service/`](./service/) — `loxmq-native.service` and `loxmq-jvm.service`.
They are **mutually exclusive** (reciprocal `Conflicts=`): run the native
unit *or* the JVM unit, never both. The deep systemd reference (hardening,
JVM flags) is in [service/README.md](./service/README.md); the end-to-end
procedure below is self-contained.

### 7.1 Filesystem layout

Everything the service reads or writes, and who owns it:

| Path                              | Holds                                             | Owner : mode     |
|-----------------------------------|---------------------------------------------------|------------------|
| `/opt/loxmq/loxmq`                | the native runner (renamed from `*-runner`)       | `loxmq:loxmq` `0755` |
| `/opt/loxmq/certs/fullchain.pem`  | TLS certificate **full chain**                    | `root:loxmq` `0640`  |
| `/opt/loxmq/certs/privkey.pem`    | TLS **private key**                               | `root:loxmq` `0640`  |
| `/etc/loxmq/env`                  | profile + secrets + host overrides (env file)     | `root:loxmq` `0640`  |
| `/var/lib/loxmq/logs/`            | rotated logs (`application.log`, `audit.log`, …)  | `loxmq:loxmq` `0750` |
| `/var/lib/loxmq/cache/`           | LoxAPP3 structure cache (`<app.id>/…`)            | `loxmq:loxmq` `0750` |
| `/var/lib/loxmq/data/`            | Home Assistant selection (`<app.id>/…`) — back it up | `loxmq:loxmq` `0750` |

> **Why `/var/lib/loxmq` and not `/opt/loxmq` for data:** the unit runs
> under `ProtectSystem=strict` with `WorkingDirectory=/opt/loxmq` read-only.
> The only writable tree is `/var/lib/loxmq`, so the unit sets
> `LOG_DIR=/var/lib/loxmq/logs`, `CACHE_DIR=/var/lib/loxmq/cache` and
> `LOXMQ_DATA_DIR=/var/lib/loxmq/data`. Leave those as-is.

### 7.2 Create the service user and directories

```bash
# System user, no shell, no home — owns the binary, logs, cache and data.
sudo adduser --system --group --no-create-home loxmq

sudo install -d -o loxmq -g loxmq -m 0750 /opt/loxmq /var/lib/loxmq \
     /var/lib/loxmq/logs /var/lib/loxmq/cache /var/lib/loxmq/data
sudo install -d -o root  -g loxmq -m 0750 /opt/loxmq/certs /etc/loxmq
```

### 7.3 TLS certificates

Copy your full chain and private key into `/opt/loxmq/certs/` under the
exact names `application-prod.yaml` expects:

```bash
sudo install -o root -g loxmq -m 0640 fullchain.pem /opt/loxmq/certs/fullchain.pem
sudo install -o root -g loxmq -m 0640 privkey.pem   /opt/loxmq/certs/privkey.pem
```

The `prod` profile references them as
`${LOXONE_CERT_DIR:/opt/loxmq/certs}/fullchain.pem` and `…/privkey.pem`.
The `loxmq` user only needs **read** (group `loxmq`, mode `0640`) — it does
not need the `ssl-cert` group with this side-car layout.

> **Renewal is live.** Quarkus polls the cert mtime every hour
> (`reload-period: PT1H`) and rebuilds the TLS context **without a restart**.
> To rotate, drop the new PEMs in place (same names/owner/mode); a central
> certbot host can `rsync --chown=root:loxmq --chmod=0640` them on renewal.
> To use the classic certbot layout instead, set
> `LOXONE_CERT_DIR=/etc/letsencrypt/live/<domain>` and add `loxmq` to the
> `ssl-cert` group.

### 7.4 Secrets and profile (`/etc/loxmq/env`)

Write the environment file the unit loads (`EnvironmentFile=-/etc/loxmq/env`).
Credentials are **Base64** (all four); hosts are plain:

```bash
sudo tee /etc/loxmq/env >/dev/null <<'EOF'
QUARKUS_PROFILE=prod

# Where the gear lives (override the *.example.com YAML defaults):
MINISERVER_HOST=miniserver.example.com
MINISERVER_PORT=443
MQTT_BROKER_HOST=broker.example.com
MQTT_BROKER_PORT=8084

# Credentials — Base64 (echo -n 'value' | base64):
LOXONE_MINISERVER_AUTH_USER=...
LOXONE_MINISERVER_AUTH_PASSWORD=...
LOXONE_TRANSPORT_SECURITY_CREDENTIALS_USER=...
LOXONE_TRANSPORT_SECURITY_CREDENTIALS_PASSWORD=...
EOF
sudo chown root:loxmq /etc/loxmq/env && sudo chmod 0640 /etc/loxmq/env
```

> Set `MINISERVER_HOST` / `MQTT_BROKER_HOST` explicitly — the YAML ships
> neutral `*.example.com` placeholders, so without these the bridge would
> never reach your gear. Use `QUARKUS_PROFILE=prod` (never `production` —
> the literal must match the profile name).

### 7.5 Install the binary and the unit

```bash
# Native binary, built with the prod profile (§5.1 with -Dquarkus.profile=prod):
sudo install -o loxmq -g loxmq -m 0755 target/loxmq-1.4.0-runner /opt/loxmq/loxmq

# systemd unit (native shown; use loxmq-jvm.service for the fast-jar):
sudo cp service/loxmq-native.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now loxmq-native.service
```

The unit pins `ExecStart=/opt/loxmq/loxmq`, `User=loxmq`,
`Restart=on-failure` (`RestartSec=45s`) with no start limit: if loxmq cannot
start — for example because the Miniserver or the broker is not reachable yet
after a power cut — systemd tries again every 45 seconds until it works. It
binds `:8443`;
port `:8080` redirects to it. To bind privileged `:443` instead, uncomment
`AmbientCapabilities=CAP_NET_BIND_SERVICE` in the unit.

### 7.6 Verify the deployment

```bash
# Health over HTTPS (use your real FQDN; -k only if the chain is self-signed):
curl -s https://loxmq.example.com:8443/q/health/live
curl -s https://loxmq.example.com:8443/q/health/ready    # UP once Miniserver + broker are connected and the command topics subscribed

# Live logs:
journalctl -u loxmq-native.service -f
```

`health/ready` flips to **UP** once `session.state` is `RUNNING` and the
broker is connected, with loxmq subscribed to the command topics (~1 s on
native). If it stays `DOWN`, jump to
**[RUNBOOK.md](./RUNBOOK.md)** — it is organised by symptom.

---

## 8. Deploy with Docker (published image)

§7 deploys the binary under `systemd` — the maintained production posture.
**This section is the alternative for users who just want to run loxmq with
Docker, with no build tools.** Pre-built images are pulled
from Docker Hub; you only configure `.env`, drop your TLS cert in `./certs`,
and read the logs.

> Full reference — image tags, day-2 operations, advanced config override —
> in **[docker/README.md](./docker/README.md)**. This is the condensed path.

### 8.1 Choose an image

Images live on Docker Hub at
**[`quaddan/loxmq`](https://hub.docker.com/r/quaddan/loxmq)**:

| Tag        | Contents                       | Architectures          | Use when                                       |
|------------|--------------------------------|------------------------|------------------------------------------------|
| `:native`  | native program (~175 MB)       | `linux/amd64` only     | x86-64 server / NAS — smallest, instant start  |
| `:jvm`     | Java version (~360 MB)         | `linux/amd64`, `arm64` | ARM hosts (Raspberry Pi, ARM NAS, Apple silicon)|
| `:latest`  | same as `:jvm` (multi-arch)    | `linux/amd64`, `arm64` | "runs anywhere"                                |

> **On ARM, use `:jvm`** (set `LOXMQ_TAG=jvm` in `.env`). The amd64-only
> `:native` image will not start on ARM.

### 8.2 Configure, certs, run

```bash
# 1. CONFIGURE — same .env as §3 (hosts, Base64 creds, your own app id).
cp .env.example .env
$EDITOR .env                              # set LOXONE_MINISERVER_APP_ID (uuidgen), hosts, creds

# 2. CERTS — prod serves HTTPS, so provide your cert + key (see §7.3).
mkdir -p certs logs cache data config
cp /path/to/fullchain.pem /path/to/privkey.pem certs/
# The container runs as uid/gid 185 — the PEM files must be readable by it:
chmod 0644 certs/fullchain.pem && chmod 0640 certs/privkey.pem
sudo chown 0:185 certs/privkey.pem
sudo chown -R 185:185 logs cache data

# 3. PULL + RUN
docker compose -f docker-compose.published.yml pull
docker compose -f docker-compose.published.yml up -d
```

The mounts: `./certs` (read-only, hot-reloaded on renewal), `./logs`,
`./cache`, and an optional `./config/application.yaml` to override any
**runtime** key (build-time keys stay baked — see
[docker/README.md](./docker/README.md)).

### 8.3 Verify and read logs

```bash
# Health over HTTPS (-k only because of any self-signed chain):
curl -sk https://localhost:8443/q/health/ready

# Live console:
docker compose -f docker-compose.published.yml logs -f
# …or the rotated files on the host: logs/application.log, error.log, warn.log,
#    commands.log, audit.log — or the built-in /logs dashboard page.
```

`health/ready` flips to **UP** once the Miniserver session reaches `RUNNING`
and the broker is connected, with loxmq subscribed to the command topics. If it stays `DOWN`, see §9 and
**[RUNBOOK.md](./RUNBOOK.md)**.

---

## 9. First-run troubleshooting

| Symptom                                                  | First thing to check                                                                          |
|----------------------------------------------------------|-----------------------------------------------------------------------------------------------|
| `Port 8080 seems to be in use by another process`        | another instance is running — find and stop the PID.                                          |
| `Boot 2/3 ✗ Bootstrap failed`, then `HTTP connect timed out` | is `MINISERVER_HOST` / `MINISERVER_PORT` reachable from the host?                         |
| `MQTT … CONNACK contained an Error Code: NOT_AUTHORIZED` | Base64 broker credentials correct, and the user exists on the broker side?                    |
| Readiness stuck `DOWN`                                   | inspect `/api/v1/state`: is `session.state` reaching `RUNNING` and `broker.connected` `true`? |
| `The profile 'prod' used to build the native image is different from the runtime profile '…'` | the profile given at start is not the one the native program was built with; it keeps the settings of the latter. Give that one, or rebuild with the profile you want (§5.1). |

For anything deeper, see **[RUNBOOK.md](./RUNBOOK.md)** (incident playbook by
symptom) and **[FAQ.md](./FAQ.md)**.
