<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# How loxmq works

A plain-language tour of what happens inside `loxmq`. You do not need it to
install or use the program — it is here for the curious and for contributors.

![loxmq architecture — Loxone Miniserver ↔ loxmq ↔ MQTT broker](assets/diagrams/loxmq-architecture.svg)

---

## The three parts

| Part               | Job                                                                       |
|--------------------|---------------------------------------------------------------------------|
| **Miniserver link** | One permanent, encrypted connection to the Miniserver                      |
| **MQTT link**       | One connection to your MQTT broker                                         |
| **Web + REST**      | The web pages and the REST API, served by loxmq itself                     |

The two links are independent: if the broker goes away, the Miniserver link
stays up, and the other way round.

## Starting up

At start, loxmq does three things in order and stops at the first failure:

1. Connect to the MQTT broker.
2. Ask the Miniserver who it is and fetch its public key.
3. Open the encrypted connection, log in, load the list of rooms / categories /
   controls, and ask the Miniserver to send state updates.

When step 3 is done the connection is **RUNNING** — the word you see on the
dashboard.

By default a failure during this first start makes the program exit, so that
the service manager (systemd, Docker) restarts it. One exception: when the
Miniserver refuses the login (wrong user name or password, disabled user, a
user that needs a login code or a new password), loxmq stays up and says why
— restarted, it would only send the same refused login again. Once it has reached RUNNING, later disconnections never stop the
program: it reconnects by itself.

## From the Miniserver to MQTT

1. The Miniserver pushes every state change in a compact binary format.
2. loxmq decodes it into "state identifier + value".
3. Each state is published on its own MQTT topic, with the retain flag, so a
   tool that connects later immediately gets the last known value.

States are published in the order they were received, so the value kept by the
broker is always the most recent one.

A message that cannot be decoded is skipped and counted; it never interrupts
the connection.

Before each message the Miniserver announces what it is and how large it will
be. loxmq holds every message against that announcement — the tables of
states, and the text answers too: a message of another size, or one that was
not announced, is skipped and counted — its content is never published or
acted upon. (If it happens while loxmq is logging in, that attempt is given up
and a new one follows.) A message is never allowed to grow in memory past what
was announced for it, nor past a ceiling (16 MiB unless you change it).

Right after connecting, the Miniserver sends the current value of **all**
states, so everything is published again after each reconnection to the
Miniserver.

The structure file (rooms, categories, controls) is kept in a small cache on
disk: it is only downloaded again when the Miniserver says it changed.

## From MQTT to the Miniserver

A command received on the `command` topic goes through these checks:

1. Is command processing switched on? (It can be paused from the web
   interface.)
2. Is it a retained message? Then it is ignored — a retained command would be
   replayed at every reconnection.
3. Is it too big, or not valid JSON? Then it is ignored.
4. It waits in a short queue. If commands arrive faster than the Miniserver
   accepts them and the queue is full, the extra ones are dropped.
5. It is encrypted and sent to the Miniserver — only if the connection is
   RUNNING. Otherwise it is dropped (commands are never kept for later).

Every decision is written to `commands.log`, so you can always find out what
happened to a command.

A command sent from the **web interface** or the **REST API** skips the queue:
it goes straight to the Miniserver and you get the result immediately.

## Staying connected

- **Keep-alive** — once a minute loxmq tells the Miniserver that it is still
  there; without it the Miniserver closes the connection after five minutes.
- **A Miniserver that vanishes** — switched off, unplugged, frozen: it closes
  nothing, the connection just goes silent. loxmq watches the line: after 3
  seconds without receiving anything it sends a WebSocket Ping, which a
  Miniserver that is there answers at once; after 10 seconds of silence it
  ends the connection itself (close code 1006) and reconnects. While the
  Miniserver sends states, no Ping goes out.
- **Reconnection** — after a lost connection loxmq retries by itself, with
  pauses that grow up to about 30 seconds. It does not wait for the Miniserver to
  confirm anything: the retry is planned as soon as the loss is noticed. When
  the Miniserver announces a restart or a firmware update, loxmq waits 30
  seconds, then tries every 15 seconds.
- **No attempt can hang** — a connection attempt that is not complete after
  30 seconds is abandoned and a new one is planned.
- **Two exceptions** — if the Miniserver says the loxmq user account was
  disabled, needs a login code (Multi-Factor Authentication) or has to set a
  new password, loxmq stops retrying until you act; if it says logins are
  blocked or that it has no free connection slot, loxmq waits two hours
  before the next attempt.
- **You stay in control** — a disconnection asked from the web interface or
  the REST API always wins: nothing reconnects until you ask for it.
- **Clean stop** — when loxmq stops, it asks the Miniserver to cancel its
  access token, then closes its connection to the Miniserver properly.
- **Access token** — the Miniserver gives loxmq a token at login. loxmq renews
  it once a day, long before it expires. States and commands keep flowing
  while it does so. When loxmq will not use the token again — it stops, or you
  disconnect — it asks the Miniserver to cancel it.
- **MQTT** — the broker connection reconnects by itself too, including when
  the broker was not reachable at the very first attempt. After each
  reconnection loxmq subscribes to the command topics again and republishes
  its status, the Miniserver information, the structure file and the last
  known value of every state — so a change that happened while the broker was
  away is not lost. A subscription the broker refuses — an access rule — is
  asked for again every 30 seconds for as long as the connection lasts, and
  the dashboard and `/q/health/ready` say meanwhile that commands cannot
  arrive. A broker that vanishes without closing anything is noticed after
  two minutes at most.
- **One connection each** — loxmq holds one connection to the Miniserver and
  one to the broker. A new one is only opened once the previous one is ended,
  and a connection that loxmq closes is dropped even when the other side no
  longer answers: nothing is left open behind.
- **Other tools are told** — two retained MQTT topics say how things stand:
  `status` (`online` / `offline`) for the connection between loxmq and the
  broker — the broker itself sets it to `offline` if loxmq vanishes — and
  `miniserver_status` for the connection between loxmq and the Miniserver
  (`"connected": true` or `false`, since when, and why when it is lost). The
  Miniserver can be reached when both say yes.

## The web interface

Each page is a simple HTML page that calls the REST API from your browser.
There is no heavy framework, nothing to install on your side, and nothing is
fetched from the internet.

- The dashboard and the live-states page receive updates pushed by the server.
- The log page asks only for the new lines; nothing runs on the server when
  the page is closed.
- Language (French / English / German) and theme (light / dark) are remembered
  per browser. The administrator can choose the default theme.
- The `/system` page can only run commands from a fixed list shipped with the
  program. Commands that touch users, tokens or encryption are not in the list.

## Home Assistant discovery

Home Assistant can create devices by itself when it finds a description of
them on the broker (MQTT discovery). loxmq publishes such descriptions for the
Loxone equipment you choose on the Home Assistant page. It is off until you
switch it on there.

- **What can be offered** — loxmq reads the structure file of the Miniserver
  and lists, control by control, what Home Assistant can show: sensors,
  switches, lights and lighting moods, blinds and gates, thermostats, meters,
  schedules, central controls and more. A control that cannot be offered — a
  security code is needed, a state is missing — is listed with the reason.
- **Nothing new on the wire** — a description only tells Home Assistant which
  topics to read and where to send commands: the state topics loxmq already
  publishes and the command topic it already listens to. A command from Home
  Assistant follows the same path as any other MQTT command.
- **Renaming keeps the device** — a device is identified by the app id and
  the address of the control, not by its name or its room.
- **Available only when it can work** — Home Assistant shows a device as
  available only while loxmq is online and connected to the Miniserver.
- **Nothing left behind** — before it publishes a description, loxmq writes
  down that it did, and it forgets it only once the broker has confirmed its
  removal. After a crash or a broker outage it still knows what to clean up.
  This record and your selection are kept in the data directory, one file per
  environment.
- **One at a time** — descriptions are published one after the other,
  retained, each confirmed by the broker. A failure is tried again 5 seconds
  later, and each reconnection to the broker checks everything again.
## Security choices

| Choice | Why |
|---|---|
| **No login** on the web interface and the REST API | loxmq is meant for a trusted home network or a VPN. Do not expose it to the internet. |
| **Encrypted connection to the Miniserver** when it has a valid certificate | If it has none, loxmq falls back to an unencrypted connection and says so on the dashboard. |
| **A new encryption key for every connection** | Commands sent to the Miniserver are encrypted with a key that is generated again at each (re)connection. |
| **Encrypted connection to the broker** when you enable it | Uses the certificates trusted by the system. |
| **Passwords outside the program** | They come from environment variables or a private file, never from the repository. |
| **One call to the internet** | Only to ask Loxone which firmware is the latest; it can be switched off (`loxone.miniserver.firmware-check.automatic`). Nothing else leaves your network. |
| **Sensitive changes are logged** | Every change to a user or a group goes to `audit.log`. |

## What loxmq writes on disk

| Where            | What                                                       |
|------------------|------------------------------------------------------------|
| log directory    | `application.log`, `warn.log`, `error.log`, `commands.log`, `audit.log` — rotated automatically |
| cache directory  | the Miniserver structure file                              |
| data directory   | your Home Assistant selection and the list of descriptions loxmq left on the broker, one file per environment — back it up |

## Limits to know

- One loxmq talks to **one** Miniserver.
- Commands received while the Miniserver connection is down are dropped, not
  replayed.
- While the Miniserver connection is down, the states on the broker keep
  their last value: `miniserver_status` is what tells another tool that they
  are no longer fresh. When the connection is back the Miniserver sends every
  state again, and loxmq publishes them.
- Daytimer and weather states are each published on a single topic. When the
  Miniserver has several daytimers, a tool that connects later only finds the
  last one published there; a tool that stays connected receives them all.

## For contributors — where things live

All the code is under `src/main/java/com/quaddan/iot/loxmq/`:

| Folder        | Content                                                          |
|---------------|------------------------------------------------------------------|
| `boot/`       | start-up sequence                                                |
| `config/`     | the settings, as typed Java interfaces                           |
| `miniserver/` | everything that talks to the Miniserver (connection, encryption, decoding, users, schedules) |
| `transport/`  | everything that talks to the MQTT broker                         |
| `discovery/`  | Home Assistant catalogue, MQTT declarations and durable selection |
| `management/` | the web pages and the REST API                                   |
| `health/`     | the health checks                                                |
| `util/`       | logging and helpers for the native build                         |

Web pages are in `src/main/resources/templates/`; most of them carry their
own script. The scripts shared by the pages, the script of the Users page, the
styles and the translations are in `src/main/resources/META-INF/resources/`.

The Loxone protocol is implemented from Loxone's official documents
(*Communicating with the Miniserver*, *Structure File*, *User Management*,
*Operating Mode Schedule*). They are not redistributed here — get them from
Loxone.
