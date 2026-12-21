<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# RUNBOOK

What to do when a running loxmq misbehaves: find the cause, then fix it.

- To install or configure loxmq, see [INSTALL.md](./INSTALL.md) and
  [CONFIGURATION.md](./CONFIGURATION.md).
- For short how-to answers, see [FAQ.md](./FAQ.md).
- To understand how loxmq works, see [ARCHITECTURE.md](./ARCHITECTURE.md).

---

## Before you start

The examples assume the installation described in
[INSTALL.md §7](./INSTALL.md#7-deploy-to-production). Adapt the values to yours.

| What                                   | Value used in the examples                             |
|----------------------------------------|--------------------------------------------------------|
| Service                                | `loxmq-native` (`loxmq-jvm` for the Java version)      |
| loxmq address, from the machine itself | `https://localhost:8443`                               |
| Log files                              | `/var/lib/loxmq/logs/`                                 |
| Settings and passwords                 | `/etc/loxmq/env`                                       |
| Miniserver                             | `miniserver.example.com:443`                           |
| MQTT broker                            | `broker.example.com:8084`                              |

- `curl -k` accepts the certificate without checking its name. It is needed on
  `localhost`, because the certificate is issued for the public name of loxmq.
- In the `staging` and `prod` profiles, port 8080 only redirects to 8443. In
  development mode use `http://localhost:8080` instead.
- `jq` only makes the answers easier to read; the commands work without it.
- With Docker, run the same `curl` commands from the host and read the logs as
  described in [docker/README.md](./docker/README.md).

---

## 1. Diagnosis in 30 seconds

Run these **in this order**. Each one either says "fine" or points to a section
below.

```bash
# 1. Is the service running, and not restarting in a loop?
systemctl status loxmq-native --no-pager

# 2. Does loxmq consider itself ready (Miniserver AND broker connected, command topics subscribed)?
curl -ks https://localhost:8443/q/health/ready | jq

# 3. The full picture: session.state should be "RUNNING", broker.connected true.
curl -ks https://localhost:8443/api/v1/state | jq '{session, broker, bootstrap}'

# 4. Are states being published? The counter must grow while states change.
curl -ks https://localhost:8443/q/metrics | grep '^binding_mqtt_publishes_messages_total'
sleep 5
curl -ks https://localhost:8443/q/metrics | grep '^binding_mqtt_publishes_messages_total'
```

If all four are fine, loxmq is fine: look elsewhere (name resolution, the
broker, the tool that reads the topics). Devices that Home Assistant should
create by itself and does not: see 3.14.

To question the **Miniserver itself** (processor load, memory, SD card,
firmware, CAN bus…), use the **`/system` page**: it runs a diagnostic command
from a fixed list and shows the raw answer. On a Miniserver that runs a real
home, stay with the read-only commands.

---

## 2. What a healthy loxmq looks like

`GET /api/v1/state` when all is well (only the fields that matter):

```json
{
    "session": {
        "state": "RUNNING",
        "lastError": null,
        "token": { "expired": false },
        "reconnect": { "pending": false }
    },
    "broker": { "connected": true },
    "bootstrap": { "status": "SUCCESS" }
}
```

At a normal start the log shows these three lines within a few seconds:

```
Boot 1/3 ✓ MQTT connected
Boot 2/3 ✓ Miniserver bootstrap complete
Boot 3/3 ✓ Miniserver session RUNNING — binding fully up
```

On the broker, two retained topics say the same to the other tools:
`…/status` is `online` (loxmq is connected to the broker) and
`…/miniserver_status` holds `"connected": true` (loxmq is connected to the
Miniserver). When the session is lost, `miniserver_status` goes to
`"connected": false` with a `reason`.

On its machine, loxmq holds **one** connection to the Miniserver and **one**
to the broker — whatever happened before (cuts, restarts, reconnections):

```bash
ss -tnp | grep loxmq          # as root
```

One line towards the port of the Miniserver, one towards the port of the
broker. The lines on loxmq's own port (`8443`) are the browsers on the web
interface. A second line towards the Miniserver shows for 30 seconds after a
page asked it something (Users, Schedules, System, the SD-card test). While
the Miniserver is off there is no line towards it.

---

## 3. Scenarios by symptom

### 3.1 `session.state` is not `RUNNING` for more than 30 s

Symptoms: `/api/v1/state` shows something other than `RUNNING` and it does not
come back by itself.

A connection attempt never stays stuck: if it has not reached `RUNNING` after
30 s (`loxone.miniserver.connection.ws.handshake-timeout`) it is abandoned and
a new one is planned. So if the state keeps coming back to the same value, the
same step fails at every attempt — the reason is in `lastError` and in the log.

**Step 1** — what fails, and at which step?

```bash
curl -ks https://localhost:8443/api/v1/state | jq '.session'

journalctl -u loxmq-native -n 100 --no-pager | \
    grep -E 'SessionTracker|SessionOrchestrator|BootstrapOrchestrator|ReconnectScheduler'
```

Look for the last `Handshake FAILED: …` or `Connection attempt failed: …`
line; the `Session state: X → FAILED` line just after it gives the step (`X`)
that failed:

| Step that fails                    | Probable cause                                                                         | What to do                                                                  |
|------------------------------------|----------------------------------------------------------------------------------------|-----------------------------------------------------------------------------|
| `CONNECTING`                       | The Miniserver cannot be reached                                                       | `getent hosts miniserver.example.com` + `nc -zv miniserver.example.com 443` |
| `AWAITING_KEY_EXCHANGE_REPLY`      | The Miniserver does not answer the first command — often a firmware update in progress | Wait, or restart the Miniserver                                             |
| `AWAITING_TOKEN_REPLY`             | The Miniserver refused the login — the log says `The Miniserver refused the login`, then why: wrong user name or password, user disabled, a user that needs a login code, a user that has to set a new password | See *How loxmq reconnects by itself* below: what loxmq does in each case and what to correct |
| `AWAITING_STRUCTURE_VERSION_REPLY` | The Miniserver answers slowly or with an error                                         | Look at the Miniserver side (Loxone Config)                                 |
| `AWAITING_STRUCTURE_FILE`          | The structure file does not arrive, or it is larger than loxmq accepts (`lastError` says `was dropped`) | Wait for the next attempt; for a very large installation see the end of 3.12 |
| `AWAITING_STATUS_UPDATE_REPLY`     | The request for state updates is refused                                               | Check the rights of the loxmq user — see 3.4                                |

Whatever the step: a `lastError` that says `does not match its header` is the
case of 3.12.

Other states you can see:

| State          | Meaning                                                                                  |
|----------------|------------------------------------------------------------------------------------------|
| `FAILED`       | The last attempt failed. The next one is normally already planned: `session.reconnect.pending` is `true`, and the `Scheduling reconnect attempt` log line says when. |
| `DISCONNECTED` | An established connection was lost. Same: the reconnection is normally already planned.  |
| `CLOSED`       | Stopped on purpose (`POST /api/v1/disconnect`, kill token, or a `POST /api/v1/connect` that gave up waiting). It stays down until `POST /api/v1/connect`. |

If `session.reconnect.pending` is `false` while the state is `FAILED` or
`DISCONNECTED`, loxmq was told not to retry: the Miniserver disabled the loxmq
user, asks it for a login code or for a new password (see below), the
bootstrap never ran (`POST /api/v1/bootstrap` first), or
`loxone.miniserver.reconnect.enable` is `false`.

**How loxmq reconnects by itself**

- **Lost connection or failed attempt** — retries with pauses that grow from
  1 s up to about 30 s (`loxone.miniserver.reconnect.*`; each pause varies
  by ±20 %, and an attempt on a Miniserver that is off takes 8 s). After a
  long outage the Miniserver is picked up again less than a minute after it
  is back.
- **Miniserver reboot or firmware update** (out-of-service notice, close codes
  `4007` / `4009`) — loxmq **waits 30 s, then retries every 15 s** until the
  Miniserver answers. Tune via
  `loxone.miniserver.reconnect.out-of-service.initial-delay` /
  `.retry-interval`.
- **Miniserver switched off, unplugged or frozen** — none of these closes the
  connection: nothing is received any more, that is all. loxmq watches the
  line: after 3 s of silence it sends a WebSocket Ping, and after 10 s
  without anything it ends the connection itself, with close code `1006`
  (`error.log`: `WS closed: code=1006 reason=nothing received from the
  Miniserver for …`), and reconnects as for any lost connection. Tune via
  `loxone.miniserver.connection.ws.ping-after-silence` /
  `.lost-after-silence`. The same code `1006` is logged when the Miniserver
  hangs up without the closing exchange (see 3.13).
- **A user was changed on the Miniserver** (close codes `4004` / `4005`) —
  the Miniserver closes the connection; loxmq logs in again at once, as after
  any lost connection.
- **Login blocked or no free connection slot** (close codes `4003` / `4008`) —
  the Miniserver asks to stay away: next attempt after
  `loxone.miniserver.reconnect.long-pause` (default 2 hours). A
  `POST /api/v1/reconnect` tries again at once.
- **loxmq user disabled on the Miniserver** (close code `4006`, or answer
  `423` to the login) — loxmq stops retrying. Re-enable the user, then
  `POST /api/v1/connect`.
- **Wrong user name or password** (answer `401` to the login) — every attempt
  is one more failed login, and after too many of them the Miniserver blocks
  loxmq. So loxmq tries three times in a row, then only once per
  `loxone.miniserver.reconnect.long-pause` (default 2 hours). At start-up it
  does **not** stop either — restarted by the service, it would send the same
  refused login again every 45 seconds. Correct the credentials in
  `/etc/loxmq/env` and restart loxmq; if the correction was made on the
  Miniserver itself, `POST /api/v1/connect` is enough.
- **The loxmq user needs a login code** (Multi-Factor Authentication, a
  Miniserver in version 17.2 or later; answers `460` to `467` to the login) —
  loxmq runs unattended and cannot enter a code, and trying again and again
  would make the Miniserver send a new code to the e-mail address of the user
  each time the previous one has expired (ten minutes).
  loxmq stops retrying; `lastError` says `needs a login code`. Give loxmq a
  user of its own without Multi-Factor Authentication — look at the groups
  of the user too, a group can require it — then `POST /api/v1/connect`
  (restart loxmq if the user name or the password changed).
- **The loxmq user has to set a new password first** (version 17.3 or later;
  answer `401` with the reason `pwdChangeRequired`) — the password is the
  right one, and the Miniserver refuses it until it is changed. loxmq stops
  retrying; `lastError` says `has to set a new password first`. Set a new
  password for the user on the Miniserver, put it in `/etc/loxmq/env` and
  restart loxmq.

**Step 2** — force a new cycle:

```bash
# Force reconnect (proper close, then a new login).
curl -ks -X POST https://localhost:8443/api/v1/reconnect | jq

# Stronger: cancel the token on the Miniserver, then log in from scratch.
# "token/kill" CLOSES the connection and does NOT reconnect by itself —
# the "connect" call is required.
curl -ks -X POST https://localhost:8443/api/v1/token/kill | jq
curl -ks -X POST https://localhost:8443/api/v1/connect | jq
```

If the log then shows `The Miniserver did not answer the closing of the
connection within PT1S — connection dropped`, the Miniserver was not
answering when loxmq closed its connection. loxmq ended it on its own side:
nothing stays open, and there is nothing to do.

### 3.2 `broker.connected` is `false`

Symptoms: the `binding_mqtt_publishes_messages_total` counter no longer moves,
the log shows an MQTT disconnection.

The two connections are independent: loxmq **keeps its Miniserver connection
when the broker goes away**. `session.state = RUNNING` together with
`broker.connected = false` is therefore a normal picture of a broker problem.

A broker that stops, or whose connection breaks, is noticed at once. A broker
that vanishes without closing anything — its machine lost its power, the
network between the two is cut — is noticed after at most twice
`loxone.transport.connection.keepalive-interval` (two minutes with the
default): until then `broker.connected` stays `true`, then `error.log` shows
`MQTT disconnected (source=CLIENT, reconnect=true): Timeout while waiting for
PINGRESP`.

What the Miniserver sends in the meantime cannot be published: it is counted
in `binding_mqtt_outbound_dropped_messages_total{reason="not_connected"}`.
Those messages are not sent later; when the broker is back, loxmq publishes
the last known value of every state again.

```bash
# 1. Does the broker answer on the network?
nc -zv broker.example.com 8084

# 2. Does it answer on its WebSocket address? A refusal of the plain request
#    is expected — a timeout or a certificate error is not.
curl -sS --include https://broker.example.com:8084/mqtt 2>&1 | head -5

# 3. Ask loxmq to connect now (the Miniserver connection is not touched).
curl -ks -X POST https://localhost:8443/api/v1/transport/connect | jq
```

If the answer says `already in progress`, loxmq is already trying to reach the
broker by itself (it retries with growing pauses, up to two minutes apart) and
will connect as soon as the broker answers — there is nothing else to do on the
loxmq side. To stop those attempts, call `POST /api/v1/transport/disconnect`.

If the connection fails at once, the broker is down or its certificate is
refused (see 3.7). If the broker refuses the user name or password, see
*NOT_AUTHORIZED* in [FAQ.md](./FAQ.md).

### 3.3 Nothing is published although everything looks fine

Symptoms: session `RUNNING`, broker connected, but
`binding_mqtt_publishes_messages_total` stays at 0 or hardly moves.

Right after each login the Miniserver sends the current value of **all** its
states, then only the changes. So:

```bash
# Force a new login: the counter must jump right after "RUNNING".
curl -ks -X POST https://localhost:8443/api/v1/reconnect | jq
journalctl -u loxmq-native --since "2 min ago" --no-pager | grep -E 'RUNNING|FAILED'
curl -ks https://localhost:8443/q/metrics | grep '^binding_mqtt_publishes_messages_total'
```

- The counter jumps, then stays still: nothing is wrong. A quiet house sends
  few changes.
- The session does not come back to `RUNNING`: see 3.1.
- The counter does not move at all after `RUNNING`: read `warn.log` and
  `error.log` (Logs page), and check that
  `loxone.miniserver.states-to-decode` still lists the kinds of states you
  expect.

### 3.4 The Users or Schedules page is refused — missing rights

Symptoms: a page or a REST call answers
`Miniserver rejected … : Code=403`.

loxmq asks the Miniserver for every right it can use
(`loxone.miniserver.app.permission`), and the Miniserver grants only the ones
the loxmq user really has. `tokenRights` is the sum of the rights granted:

```bash
curl -ks https://localhost:8443/api/v1/state | jq '.session.token.tokenRights'
```

| Page         | Loxone right needed | Value |
|--------------|---------------------|------:|
| `/schedules` | Op-Modes            |   128 |
| `/users`     | User-Mgmt           |  2048 |

To test one right, replace `RIGHTS` with the number you got:

```bash
echo $(( RIGHTS & 2048 ))     # prints 2048 when User-Mgmt is granted, 0 when it is not
```

If a right is missing, give it to the loxmq user in Loxone Config, then cancel
the token and log in again, so that a new token is issued:

```bash
curl -ks -X POST https://localhost:8443/api/v1/token/kill | jq
curl -ks -X POST https://localhost:8443/api/v1/connect | jq
```

A reconnection alone is not enough: as long as its token is not cancelled, the
Miniserver hands the same token back at each login.

### 3.5 `/states` or `/commands`: the room and category lists are empty

The lists come from the Miniserver structure file, loaded during the login.

1. **Most often:** the Miniserver connection is not `RUNNING` — check the
   dashboard, then 3.1. Reload the page once it is `RUNNING`.
2. **Native program only, after a change in the code:** the page could not be
   built. Look for this line:

   ```bash
   grep 'Failed to serialise' /var/lib/loxmq/logs/warn.log
   ```

   If it is there, it is a build problem, not an operating one: see *The one
   rule to remember* in [NATIVE.md](./NATIVE.md).

### 3.6 A page keeps losing its live connection

Symptoms: on `/` or `/states`, the live updates stop and start again every few
seconds.

- **Behind a reverse proxy:** the proxy buffers or cuts the long connection
  used for live updates (`/api/v1/state/stream`). See *Can I put loxmq behind
  a reverse proxy?* in [FAQ.md](./FAQ.md).
- **loxmq itself restarts:** check `systemctl status loxmq-native` (see 3.9).
- **Only one browser is affected:** try another tab or another browser.

A browser that is too slow to follow does not get disconnected; it simply
misses some updates. On `/states`, use the filters: the page then draws only
the rows you asked for.

### 3.7 A certificate is refused

Symptoms:

- the browser refuses `https://<loxmq address>:8443/`, or
- loxmq does not connect to the broker and logs `PKIX path building failed`
  (the broker certificate is expired or not trusted by the system).

```bash
# Expiry dates of the broker certificate.
echo | openssl s_client -servername broker.example.com -connect broker.example.com:8084 2>/dev/null | \
    openssl x509 -noout -dates

# The certificate served by loxmq.
ls -la /opt/loxmq/certs/
openssl x509 -in /opt/loxmq/certs/fullchain.pem -noout -dates
```

To replace the loxmq certificate, put the new `fullchain.pem` and
`privkey.pem` in `/opt/loxmq/certs/` under the same names (owner `root:loxmq`,
mode `0640`). loxmq re-reads them every hour without a restart; restart the
service if you do not want to wait. Details in
[INSTALL.md §7.3](./INSTALL.md#73-tls-certificates).

For a refused **Miniserver** certificate, see *Why does loxmq not connect to
the Miniserver over HTTPS?* in [FAQ.md](./FAQ.md).

### 3.8 The disk is full

Symptoms: `No space left on device` in the journal, or the log files stop
growing.

```bash
df -h /var/lib/loxmq
du -sh /var/lib/loxmq/logs/
ls -la /var/lib/loxmq/logs/
```

Each of the five log files starts a new file at 20 MB and keeps 30 old ones,
so the folder can reach about 3 GB. To free space, delete the old files — the
current ones are never touched:

```bash
# From loxmq (same as "Delete old logs" on the Logs page):
curl -ks -X DELETE https://localhost:8443/api/v1/logs/old | jq

# Or by hand, keeping the last 7 days:
find /var/lib/loxmq/logs -name '*.log.*' -mtime +7 -delete
```

To keep fewer old files for good, lower `max-backup-index` in the logging
settings (`quarkus.log.file.rotation` and `quarkus.log.handler.file.*.rotation`,
see `application.yaml`).

### 3.9 The service restarts in a loop

Symptoms: `systemctl status` shows `activating (auto-restart)` again and again.

```bash
journalctl -u loxmq-native -p err --since "10 min ago" --no-pager
```

If the journal shows `Boot 1/3 ✗`, `Boot 2/3 ✗` or `Boot 3/3 ✗`, loxmq could
not reach the broker or the Miniserver when it started (typical after a power
cut, while they are still starting). It exits and systemd starts it again
every 45 seconds, with no limit: it settles by itself once they answer. It is
only a problem if it lasts — then check the addresses and the credentials.

Other causes:

| What the journal says                                   | Cause                                                              | What to do                                                                 |
|---------------------------------------------------------|--------------------------------------------------------------------|----------------------------------------------------------------------------|
| An error naming `fullchain.pem` or `privkey.pem`        | The certificate files are missing, or the `loxmq` user cannot read them | Check `/opt/loxmq/certs/` — see 3.7                                    |
| `Address already in use` (8443 or 8080)                 | A previous loxmq did not stop, or another program uses the port    | Find the process with the command below, then stop it                      |
| `The profile 'prod' used to build the native image is different from the runtime profile '…'` | The profile given at start is not the one the native program was built with; it keeps the settings of the latter | Set `QUARKUS_PROFILE` to the profile it was built with (`prod` for the published one), or build it again with the profile you want — see [INSTALL.md §5](./INSTALL.md#5-build-and-run--native-binary) |
| The program cannot be started at all                    | Incomplete download, or a program built for another kind of machine | Check the checksum and download it again; on ARM use the Java version — see [INSTALL.md](./INSTALL.md#quick-install--prebuilt-native-binary) |

```bash
sudo ss -tlnp | grep -E ':(8443|8080)'
```

### 3.10 The metrics are missing

Symptoms: your monitoring tool no longer collects the counters, or
`/q/metrics` is empty.

```bash
curl -ks https://localhost:8443/q/metrics | head -20
```

If loxmq answers here but your monitoring tool gets nothing, the problem is
between the two: firewall, address, or a tool that does not follow the
redirection from port 8080 to 8443.

### 3.11 Commands sent on MQTT do not reach the Miniserver

Symptoms: a tool (Home Assistant…) publishes on `…/command` or `…/api` but the
device does not move.

**First: does the command reach loxmq at all?** When `commands.log` has no
line for it, it did not, and the broker holds the reason:

- **The broker refused the subscription.** The connection is up and states are
  published, but loxmq is not subscribed to the command topics: the access
  rules of the broker do not let its user subscribe there. `/q/health/ready`
  reports `mqtt-commands` `DOWN` with the answer of the broker
  (`NOT_AUTHORIZED` most of the time), the dashboard shows **Subscribed to
  commands: NO**, and `warn.log` has a line starting with `No subscription to`.
  Let the user subscribe to `iot/loxmq/<app-id>/command` and `…/api` on the
  broker: loxmq asks again every 30 seconds
  (`loxone.transport.topics.subscribe.retry-interval`) and the commands
  arrive — no restart needed.
- **The broker accepted the subscription and delivers nothing.** A Mosquitto
  access file (`acl_file`) that gives the user `write` but not `read` on these
  topics does that: there is no refusal, so nothing loxmq can see —
  `mqtt-commands` stays `UP`. Give the user `readwrite` on
  `iot/loxmq/<app-id>/#`.

```bash
curl -ks https://localhost:8443/q/health/ready | jq '.checks[] | select(.name == "mqtt-commands")'
journalctl -u loxmq-native -g 'No subscription to' --since '-1h'
```

When the command does reach loxmq, `commands.log` says what became of it.
A command can be dropped on purpose, for several reasons. `commands.log` says
which one; each of them is also counted in
`binding_mqtt_inbound_dropped_messages_total{reason=…}`:

- **`DROP-DISABLED`** (`reason=disabled`) — the processing of MQTT commands is
  **switched off** (the switch at the top of the `/commands` page, or
  `PUT /api/v1/commands/inbound`). Switch it back on (see §4). It comes back on
  by itself when loxmq restarts.
- **`DROP-QUEUE-FULL`** (`reason=queue_full`) — commands arrived faster than
  the Miniserver accepts them and the waiting queue overflowed
  (`loxone.transport.security.inbound-queue-capacity`, default `256`). A short
  burst sorts itself out; a lasting flood points at the tool that publishes.
- **`DROP-RETAINED`**, **`DROP-OVERSIZED`**, **`DROP-MALFORMED`**
  (`reason=retained`, `oversized`, `malformed`) — the message
  was published with the retain flag, is too big, or cannot be used: not valid
  JSON, a part missing (`uuid`, `command`…), or a control character where
  there cannot be one. The line ends with the reason (`err=…`).
- **`DROP-NOT-RUNNING`** (`reason=not_running`) — the command was accepted,
  but the Miniserver connection was not (or no longer) `RUNNING` when loxmq
  wanted to send it. `warn.log` shows
  `Dropping command <uuid>/<cmd> — session is <state> (not RUNNING)`.
  A command that arrives while loxmq is stopping gets the same verdict.
- **`SEND-FAILED`** (`reason=send_failed`) — the connection was `RUNNING` but
  did not take the command, usually because it was being lost at that very
  moment. `warn.log` has a line starting with `Could not send`; when the
  connection is lost, loxmq reconnects by itself (see 3.1).

  **A burst of these right after every start is expected.** loxmq listens for
  commands as soon as the broker is connected, a few moments before the
  Miniserver connection is ready. Commands that arrive in between are dropped;
  a tool that publishes values regularly simply gets the next one through.
  **Only investigate if the drops go on long after the start** — then the
  session does not reach `RUNNING`: see 3.1.

```bash
curl -ks https://localhost:8443/q/metrics | grep 'binding_mqtt_inbound_dropped_messages_total'
curl -ks https://localhost:8443/api/v1/commands/inbound     # {"enabled":true|false}
tail -F /var/lib/loxmq/logs/commands.log | grep 'DROP-'
journalctl -u loxmq-native -g 'not RUNNING' --since '-10min'
```

---

### 3.12 Messages that do not match what the Miniserver announced

Symptoms: `binding_miniserver_header_mismatches_total` is not 0; `warn.log`
has lines starting with `State table that does not match its header`,
`Text message that does not match its header` or
`Message dropped while it was being received`.

Before each message the Miniserver announces what it is and how large it will
be, in bytes. loxmq compares every message with that announcement
(`binding_miniserver_header_checks_total` counts the comparisons):

- A table of states of another size, or one that was not announced, is **not
  decoded**: nothing from it is published, and the broker keeps the previous
  value of those states.
- A text answer of another size, or one that was not announced, is **not
  processed**. While loxmq is logging in, the attempt fails (`lastError` says
  `does not match its header`) and a new one is planned; once the session is
  `RUNNING`, the answer is skipped — the answer to a command is then missing
  on `command_response`.
- A message that grows past the size announced for it is dropped while it is
  being received.

```bash
curl -ks https://localhost:8443/q/metrics | \
    grep -E '^binding_miniserver_header_checks_total|^binding_miniserver_header_mismatches_total'
```

- The counter moved and stopped: the states of the skipped tables keep their
  previous value on the broker until they change again. To bring every state
  up to date at once, reconnect — `POST /api/v1/reconnect`, or "Force
  reconnect" on the dashboard: the Miniserver then sends all its states again.
- It keeps growing, also after a reconnection — or loxmq cannot log in any
  more: the lines of `warn.log` say what did not match (the first five are
  written, then one in a hundred). Set
  `loxone.miniserver.header-check=observe` and restart loxmq: it then handles
  those messages as it did before this check existed, and goes on counting
  them. Use it to keep loxmq working, and report the lines.

A line `Message dropped while it was being received: … grew past … bytes
(loxone.miniserver.connection.ws.max-message-bytes)` is another matter: a
message was larger than the largest one loxmq accepts. If it is the structure
file of a very large installation — loxmq then cannot log in — raise that
setting.

### 3.13 The connection is ended with code `1006`

Symptoms: `error.log` shows `WS closed: code=1006 …`; the session goes to
`DISCONNECTED`, then comes back.

`1006` is not a code the Miniserver sends: it means "the connection ended
without a closure". The reason on the same line tells which of two cases it
is:

- **`reason=nothing received from the Miniserver for … s`** — loxmq ended the
  connection itself: nothing came for
  `loxone.miniserver.connection.ws.lost-after-silence` (10 s), not even the
  answer to its Pings. This is what a Miniserver that is switched off,
  unplugged or cut off from the network looks like — it closes nothing.
  loxmq reconnects as soon as the Miniserver is back.
- **an empty reason** — the Miniserver ended the connection without the
  closing exchange: it just hung up, as a device that shuts down can do.

If the first case shows up while the Miniserver is on and reachable, the line
between the two is not reliable (a Wi-Fi bridge, a VPN, an overloaded switch)
or the Miniserver stops answering for seconds at a time. Look at the network
first, and at the response time on the dashboard (*Miniserver — KeepAlive*).
To be more patient, raise the limit — for instance
`LOXONE_MINISERVER_CONNECTION_WS_LOST_AFTER_SILENCE=PT30S`: a real cut is then
noticed after 30 s instead of 10.

---

### 3.14 Home Assistant does not create the devices

Symptoms: discovery is enabled on the Home Assistant page and equipment is
ticked, but nothing appears in Home Assistant.

```bash
curl -ks https://localhost:8443/api/v1/home-assistant \
  | jq '{enabled, prefix, issue, error, brokerConnected, catalogAvailable, lastSync}'
```

- **"Apply" fails with "The Home Assistant data cannot be written to …"**
  (the REST API answers `503`) — loxmq cannot write in the folder the message
  names, for the reason it gives in brackets; nothing was changed. `warn.log`
  says the same. On a service installation, install the service file of
  this release: it sets `LOXMQ_DATA_DIR=/var/lib/loxmq/data`. With Docker,
  create the `data` folder and give it to the container user
  (`sudo chown -R 185:185 data`). Then apply again.
- **`issue` is not `null`** — a setting discovery needs is off. Nothing new is
  published until it is put back; what was already published stays.
  - `batchMode`: `loxone.transport.mode` must be `SINGLE`.
  - `type2Disabled`: add `2` to `loxone.miniserver.states-to-decode`.
  - `willDisabled`: turn `loxone.transport.topics.will.enable` back on.
  - `storageError`: the data file cannot be read; `error` says why (rights on
    the data directory, a damaged file), and so does `warn.log`.
- **`catalogAvailable` is `false`** — the structure file has not arrived yet:
  the session with the Miniserver must be `RUNNING` (see 3.1).
- **Rows stay "Pending synchronization" and `error` names a publication** —
  the broker refuses it. Its access rule must let loxmq publish retained
  messages under `<prefix>/device/#`. loxmq tries again every 5 seconds.
- **Rows say "Published to broker" but Home Assistant shows nothing** — Home
  Assistant listens to another prefix (the discovery prefix of its MQTT
  integration) or its discovery is off. Look at what the broker holds under
  `<prefix>/device/+/config` (see *Look at what the broker holds* in 4).

### Restart the service

```bash
systemctl restart loxmq-native

# …and watch it start:
systemctl restart loxmq-native && journalctl -u loxmq-native -f
```

### Reconnect to the Miniserver (the broker is not touched)

```bash
curl -ks -X POST https://localhost:8443/api/v1/reconnect | jq
```

### Cancel the token and log in from scratch

A last resort, useful after changing the password of the loxmq user or when a
broken token is suspected:

```bash
curl -ks -X POST https://localhost:8443/api/v1/token/kill | jq
curl -ks -X POST https://localhost:8443/api/v1/connect | jq
```

The first call cancels the token on the Miniserver and closes the connection.
Its answer says whether the Miniserver confirmed: `"tokenCancelled": true`.
When it is `false`, the connection is closed all the same and `warn.log` says
why (no answer in time, refusal, Miniserver not reachable); the token then
stays valid until it expires. The connection stays closed (no automatic
reconnection) until the second call, which logs in from scratch.

`POST /api/v1/disconnect` cancels the token too, and answers the same way —
unless `loxone.miniserver.security.token.kill-on-close` is `false`.
`POST /api/v1/reconnect` does not: it logs in again at once.

### Reconnect to the broker (the Miniserver is not touched)

```bash
curl -ks -X POST https://localhost:8443/api/v1/transport/disconnect | jq
sleep 2
curl -ks -X POST https://localhost:8443/api/v1/transport/connect    | jq
```

### Empty the structure file cache

The cache is in `/var/lib/loxmq/cache/<app-id>/`. Empty it if the rooms,
categories or controls shown by loxmq no longer match the Miniserver:

```bash
systemctl stop loxmq-native
rm -rf /var/lib/loxmq/cache/*
systemctl start loxmq-native
```

At the next login loxmq downloads the structure file again.

### Look at what the broker holds

```bash
mosquitto_sub -h broker.example.com -p 1883 -t 'iot/loxmq/<app-id>/#' -v -C 100
```

Use the plain MQTT port of your broker if it has one (1883 here), or a
graphical tool such as MQTT Explorer.

Reading is harmless. **Never delete the retained messages of a production
installation without the agreement of its owner:** other tools (Home
Assistant…) rely on them, and wiping them breaks their automations.

### Pause or resume the commands coming from MQTT

Stops the commands **received** on `…/command` and `…/api` from being sent to
the Miniserver. Commands sent from the Commands page still work. The pause
ends when loxmq restarts.

```bash
curl -ks https://localhost:8443/api/v1/commands/inbound                        # current setting
curl -ks -X PUT -H 'Content-Type: application/json' \
     -d '{"enabled":false}' https://localhost:8443/api/v1/commands/inbound     # pause
curl -ks -X PUT -H 'Content-Type: application/json' \
     -d '{"enabled":true}'  https://localhost:8443/api/v1/commands/inbound     # resume
```

Or use the switch at the top of the `/commands` page (its label turns red
while paused).

### Run the SD-card test or the firmware check again

Both run once at each login to the Miniserver. To run them again without
restarting, use the dashboard buttons or:

```bash
curl -ks -X POST https://localhost:8443/api/v1/sdcard/test    | jq   # healthy, detail, checkedAt
curl -ks -X POST https://localhost:8443/api/v1/firmware/check | jq   # upToDate, latest, checkedAt
```

### Delete the old log files

Only the archived files are removed, never the current ones:

```bash
curl -ks -X DELETE https://localhost:8443/api/v1/logs/old | jq   # deleted, freedBytes
```

### Send a command to a control by hand

```bash
# This acts on a REAL device. It is recorded in commands.log (label "rest").
curl -ks -X POST -H 'Content-Type: application/json' \
     -d '{"uuid":"<control uuid>","command":"on"}' https://localhost:8443/api/v1/commands | jq
```

The command goes straight to the Miniserver (not through MQTT). The answer is
`200` when sent, `409` when the Miniserver connection is not `RUNNING`, `502`
when sending failed. The `/commands` page does the same with lists to choose
from.

---

## 5. Useful commands

### The journal, filtered

```bash
# Warnings and errors only.
journalctl -u loxmq-native -p warning --since "1 hour ago"

# Only the Miniserver connection.
journalctl -u loxmq-native --since "1 hour ago" | \
    grep -E 'SessionTracker|SessionOrchestrator|ReconnectScheduler'
```

### The log files

```bash
tail -F /var/lib/loxmq/logs/application.log    # everything
tail -F /var/lib/loxmq/logs/error.log          # errors only — the first place to look
tail -F /var/lib/loxmq/logs/commands.log       # what happened to every command
```

### The counters

```bash
curl -ks https://localhost:8443/q/metrics | grep -E '^binding_'
```

| Counter                                                 | Meaning                                                            |
|---------------------------------------------------------|--------------------------------------------------------------------|
| `binding_mqtt_publishes_messages_total`                 | Messages published on MQTT, all topics together                    |
| `binding_mqtt_inbound_dropped_messages_total{reason=…}` | MQTT commands dropped (see 3.11). `reason` is `retained`, `oversized`, `malformed`, `queue_full`, `disabled`, `not_running` or `send_failed`. Normally 0, apart from a few `not_running` at start-up |
| `binding_mqtt_outbound_dropped_messages_total{reason=…}` | Messages loxmq could not publish. `reason` is `not_connected` (the broker was away, see 3.2) or `failed` (the broker did not take the message). Grows only during a broker problem |
| `binding_miniserver_decoding_failures_total`            | Messages of the Miniserver that loxmq could not read and skipped. Normally 0 — see `warn.log` if it grows |
| `binding_miniserver_header_checks_total`                | Messages (tables of states, text answers) whose size was compared with the size the Miniserver had announced. Grows all the time |
| `binding_miniserver_header_mismatches_total`            | Messages that did not match the announcement. Normally 0 — see 3.12 |
| `binding_miniserver_keepalive_rtt_seconds…`             | Response time of the Miniserver to the keepalive                   |
| `binding_session_state_ordinal`                         | `7` when `RUNNING`. `0` = `DISCONNECTED`, `9` = `FAILED`, `10` = `CLOSED`; `1` to `6` are the login steps |
| `binding_broker_connected`                              | `1` when the broker is connected, `0` otherwise                    |

---

## 6. When it is not an operating problem

These need a change in loxmq itself and a new release, not a restart:

- **Upgrading a library** loxmq is built on.
- **A page answers with empty data in the native program only** — a class is
  missing from the native build list. See [NATIVE.md](./NATIVE.md).
- **Changing the MQTT topics or the format of the messages** — the tools that
  read them (Home Assistant…) depend on it; agree on it with their owner first.
- **Changing the login or the encryption towards the Miniserver** — it must be
  checked against Loxone's official documents.

And one rule that is not technical: **never modify or wipe the retained
messages of a production installation** without the agreement of its owner.

---

## 7. Quick reference

### Pages

| Page         | What it is for                                                        |
|--------------|-----------------------------------------------------------------------|
| `/`          | Dashboard: both connections, health, actions                          |
| `/states`    | States as they change, with filters                                   |
| `/commands`  | Send a command to a control; pause the commands coming from MQTT      |
| `/home-assistant` | Choose the equipment Home Assistant creates by itself (MQTT discovery) |
| `/schedules` | The operating-mode calendar of the Miniserver                         |
| `/users`     | Users and groups of the Miniserver                                    |
| `/logs`      | Read the log files, follow them live, delete the old ones             |
| `/system`    | Run a Miniserver diagnostic command                                   |

Each page is described in [ADMIN.md](./ADMIN.md).

### Health

| Address           | Purpose                                              |
|-------------------|------------------------------------------------------|
| `/q/health/ready` | "Is everything connected?" (Miniserver, broker, command topics) |
| `/q/health/live`  | "Is the program running?"                            |
| `/q/metrics`      | The counters                                         |
| `/q/swagger-ui`   | The whole REST API, with every call and its answers  |

### REST calls used in this document

| Purpose                              | Call                                                      |
|--------------------------------------|-----------------------------------------------------------|
| State of loxmq                       | `GET /api/v1/state`                                       |
| Live updates                         | `GET /api/v1/state/stream`                                |
| Last value of every state            | `GET /api/v1/state/current`                               |
| Ask the Miniserver who it is         | `POST /api/v1/bootstrap`                                  |
| Log in to the Miniserver             | `POST /api/v1/connect`                                    |
| Both of the above in one call        | `POST /api/v1/connect-with-bootstrap`                     |
| Close the Miniserver connection      | `POST /api/v1/disconnect`                                 |
| Close it and log in again            | `POST /api/v1/reconnect`                                  |
| Restart the Miniserver               | `POST /api/v1/reboot`                                     |
| Renew / cancel the token             | `POST /api/v1/token/refresh`, `POST /api/v1/token/kill`   |
| Broker connection                    | `POST /api/v1/transport/connect`, `…/disconnect`; `GET /api/v1/transport/status` |
| Send a command                       | `POST /api/v1/commands` (`uuid`, `command`)               |
| Pause the commands coming from MQTT  | `GET` / `PUT /api/v1/commands/inbound` (`enabled`)        |
| Run a diagnostic command             | `POST /api/v1/system-command` (`command`)                 |
| SD-card test, firmware check         | `POST /api/v1/sdcard/test`, `POST /api/v1/firmware/check` |
| Log files                            | `GET /api/v1/logs`, `GET /api/v1/logs/{name}?tail=N`      |
| Delete the old log files             | `DELETE /api/v1/logs/old`                                 |
| Home Assistant discovery             | `GET` / `PUT /api/v1/home-assistant`                        |

The calls behind the Schedules and Users pages (`/api/v1/schedules`,
`/api/v1/users`, `/api/v1/groups`) are listed in `/q/swagger-ui`. Disabling or
deleting an administrator account is refused unless `?force=true` is added.

### Log files

All in `/var/lib/loxmq/logs/`:

| File              | Content                                                                              |
|-------------------|--------------------------------------------------------------------------------------|
| `application.log` | Everything                                                                           |
| `error.log`       | Errors only, with their details. Empty when all is well — **the first place to look** |
| `warn.log`        | Warnings only (errors are in `error.log`). Look here when `error.log` is empty but something behaves oddly |
| `commands.log`    | Every command — received on MQTT or sent from the web interface — and what happened to it |
| `audit.log`       | Every change to users and groups: creation, edition, deletion, disabling, group membership, passwords and codes, NFC tags. A refused or forced operation on an administrator account is logged as a warning |
