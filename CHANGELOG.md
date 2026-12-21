<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning 2.0](https://semver.org/spec/v2.0.0.html).

## [1.4.0] - 2026-12-21

> **Upgrading a service installation: install the new service file too.** It
> tells loxmq where to keep the Home Assistant selection
> (`LOXMQ_DATA_DIR=/var/lib/loxmq/data`). Without it loxmq would write under
> `/opt/loxmq`, which the service cannot write to, and enabling discovery
> would fail.
>
> ```bash
> sudo cp loxmq-native.service /etc/systemd/system/
> sudo systemctl daemon-reload
> sudo systemctl restart loxmq-native.service
> ```
>
> Use `loxmq-jvm.service` for the Java version. **Docker:** the Compose file
> now mounts a `data` folder next to `logs` and `cache`; create it, owned by
> the container user (`sudo chown -R 185:185 data`).

### New

- **Home Assistant can create the Loxone devices by itself** (MQTT
  discovery). On the new **Home Assistant** page, choose the equipment,
  preview what will be added, updated or removed, and apply. Off until you
  switch it on.
- Supported: sensors (`InfoOnlyAnalog`, `InfoOnlyDigital`, the latter
  optionally shown as a window), switches, dimmers, colour lights
  (`ColorPickerV2`: brightness, white temperature, and colour for RGB and
  Lumitech circuits), lighting moods as scenes, blinds with their position
  and tilt (`Jalousie`), garage doors and gates (`Gate`), heating-only or
  cooling-only thermostats (`IRoomControllerV2`), meters, window and door
  monitors, schedules, alarm clocks, Tracker logs, NFC Code Touch readers,
  energy flow monitors, sliders, pushbuttons, and one button per group action
  of the central gate, blind and lighting controls. Equipment that needs a
  security code cannot be controlled from Home Assistant.
- **A renamed control keeps its device** in Home Assistant. A device is shown
  available only while loxmq and the Miniserver are both online.
- **Nothing is left behind on the broker**: the selection and the list of
  what loxmq published are kept on disk, through restarts and broker outages.
  Unticking an equipment, or disabling discovery, removes it from Home
  Assistant; the selection is kept.
- Development, staging and production each have their own selection and
  prefix. The prefix comes from `LOXMQ_DISCOVERY_PREFIX` (default
  `homeassistant`) and can be changed on the page; changing it moves the
  published devices.
- Discovery needs the default MQTT settings: one topic per state (`SINGLE`),
  numeric states (type 2) and the last will. Colour lights, lighting moods,
  Tracker logs and the state of each door or window also need the text states
  (type 3).
- New settings: `loxone.discovery.prefix`, `loxone.discovery.data-directory`
  (`LOXMQ_DATA_DIR`) and `loxone.management.home-assistant-page-visible`
  (`false` hides the page).

### Changed

- The service files and the Compose file keep the discovery data in
  `/var/lib/loxmq/data` (see the note above).
- A QoS above 2 in the settings is now refused when loxmq starts, with a clear
  message. Before, it was accepted and failed later, at the first use.
- The log viewer (`/logs`) now opens with **auto (1s)** enabled. The selected
  file refreshes every second until you uncheck the option.

### Fixed

- **The firmware check kept the version of the Miniserver read when loxmq
  started.** After an update of the Miniserver while loxmq was running, the
  dashboard still showed the former version and **Check firmware** still said
  an update was available, until loxmq was restarted. Each check now asks the
  Miniserver for its version first; the dashboard shows the new one.

### Documentation

- ADMIN: the Home Assistant page, step by step, with what each kind of
  equipment gives in Home Assistant. The README shows the page.
- RUNBOOK 3.14 (Home Assistant does not create the devices) and a FAQ answer
  on discovery.
- INSTALL, the Docker Hub page and the service README: the new `data` folder.
  SECURITY: what the Home Assistant page allows without a login.

### Maintenance

- New tests for discovery: the list of equipment offered, stable identities,
  what is kept on disk, a publication the broker does not confirm, changes
  made at the same time; an integration test with a real Mosquitto broker for
  publication and removal.
- The unit and integration tests now also run on Windows. Line endings are
  fixed by the repository, whatever the settings of the machine.
- Build tools updated.

## [1.3.1] - 2026-12-01

> **Upgrading from 1.3.0: replacing the program is enough** — the service file
> has not changed. Coming from an earlier version, install the service file of
> this release too (the notes of 1.3.0 say why).

### New

- **The dashboard says whether commands can arrive.** A broker can accept the
  connection of loxmq and refuse its subscription to the command topics (an
  access rule). The MQTT panel now shows **Subscribed to commands**, with the
  answer of the broker when it refused; `GET /api/v1/transport/status` adds
  `commandsSubscribed` (and `commandsProblem` when the broker refused).
- New setting `loxone.transport.topics.subscribe.retry-interval` (default
  30 seconds): how long loxmq waits before it asks the broker again.

### Changed

- **`/q/health/ready` is `UP` only when the command topics are subscribed
  too** (new check `mqtt-commands`): a tool that watches it now sees a refused
  subscription.

### Fixed

- **A subscription the broker refused was not asked for again** on the same
  connection: commands stayed lost until loxmq reconnected to the broker, even
  once the rule was corrected, and only one line of the log said so. loxmq now
  asks again every 30 seconds, and says so on the dashboard and in
  `/q/health/ready`.
- **An old attempt to connect to the Miniserver could cut the new
  connection.** After a disconnect and a connect in quick succession, an
  attempt that was held up could drop the connection of the newer one, or
  change its encryption key. Such an attempt now opens nothing and changes
  nothing.

### Documentation

- RUNBOOK (3.11) and FAQ: commands that never reach loxmq — a subscription the
  broker refuses, or a broker that accepts it and delivers nothing (a
  Mosquitto access file without read access).
- CONFIGURATION, INSTALL, ADMIN, ARCHITECTURE and README: the subscription to
  the command topics. The README lists four things to have at hand, not three.

### Maintenance

- New tests: a real broker that refuses the subscription to the command topics
  and accepts it once its rule is corrected; a broker that comes back at the
  very moment a request goes out; an attempt to connect to the Miniserver held
  up while a newer one takes its place.
- A test that failed now and then on the build server no longer depends on
  when a background task writes to the log.

## [1.3.0] - 2026-11-30

> **Upgrading an existing service installation: install the new service file too.**
> Replacing the program is not enough. The service file of the earlier
> versions lets systemd give up after three failed starts: after a power cut,
> if the Miniserver or the broker takes more than about two minutes to come
> back, loxmq stays stopped until someone restarts it by hand. The new file
> keeps trying.
>
> ```bash
> sudo cp loxmq-native.service /etc/systemd/system/
> sudo systemctl daemon-reload
> sudo systemctl restart loxmq-native.service
> grep StartLimit /etc/systemd/system/loxmq-native.service
> # must show: StartLimitIntervalSec = 0
> ```
>
> Both service files come with the release. Use `loxmq-jvm.service` for the
> Java version. Docker installations are not concerned.

### New

- **Light and dark theme.** A ☀️ / 🌙 button next to the language selector, on
  every page. Your choice is remembered by your browser. Buttons keep their
  colours in both themes.
- **Default theme setting.** `loxone.management.default-theme`
  (`LOXONE_MANAGEMENT_DEFAULT_THEME`): `auto` (follow the browser — the
  default), `light` or `dark`. It applies to browsers that have not chosen a
  theme yet; a personal choice always wins.
- **The automatic firmware check can be switched off.**
  `loxone.miniserver.firmware-check.automatic`
  (`LOXONE_MINISERVER_FIRMWARE_CHECK_AUTOMATIC`, default `true`). With
  `false`, loxmq only asks Loxone's update server when you press the button
  on the dashboard; nothing else leaves your network.
- **Every message is checked against what the Miniserver announces.** Before
  each message the Miniserver says what it is and how large it will be. loxmq
  now compares, before it does anything with the message: a table of states
  of another size, or one that was not announced, is not decoded — nothing
  from it is published; a text answer of another size, or one that was not
  announced, is not processed (during the login the attempt fails and loxmq
  tries again). Both are counted (`binding_miniserver_header_checks_total`,
  `binding_miniserver_header_mismatches_total`, see RUNBOOK 3.12). Until now
  the announced size was read and never used. New setting
  `loxone.miniserver.header-check`: `enforce` by default; `observe` handles
  the messages as before and only counts.
- **A message can no longer grow without limit in memory.** A message arrives
  in pieces that loxmq puts together. It now stops at the size announced for
  the message, and in any case at a ceiling (new setting
  `loxone.miniserver.connection.ws.max-message-bytes`, 16 MiB by default): a
  message that goes past is dropped, counted and logged, and the connection
  goes on (during the login, that attempt fails and loxmq tries again).
- **The access token is cancelled when it will not be used again.** When
  loxmq stops, and when you press **Disconnect**, it now asks the Miniserver to
  cancel its token before it closes the connection — until now the token
  stayed valid on the Miniserver for weeks after loxmq had forgotten it. The
  wait for the Miniserver's answer is short (two seconds at most) and the
  connection is closed whatever the answer. **Force reconnect** keeps the
  token: it logs in again at once. New setting
  `loxone.miniserver.security.token.kill-on-close` (default `true`); `false`
  leaves the token to expire on its own.
- **Logins that need a person are recognised (Miniserver 17.2 and 17.3).**
  Since these versions a Miniserver can ask a user for a login code that it
  sends by e-mail (Multi-Factor Authentication), or make it set a new password
  before its next login. loxmq runs unattended and can do neither. It now
  recognises both answers, says which one it got (dashboard, log) and stops
  trying until you press **Connect**. Until now it tried again every few
  minutes for ever — and when a login code is asked for, each attempt can make
  the Miniserver send one more e-mail. Give loxmq a user account of its own,
  without Multi-Factor Authentication (FAQ, RUNBOOK 3.1).
- **The connection to the Miniserver has its own MQTT topic.**
  `…/miniserver_status` (retained) tells whether loxmq is connected to the
  Miniserver: `{"connected": true, "since": "…"}`, or `"connected": false`
  with a `reason`. Published at each change, at each connection to the
  broker, and when loxmq stops. Until now nothing on MQTT said that the
  Miniserver was lost — `status` only tells whether loxmq is connected to the
  broker. The FAQ shows how to make one Home Assistant sensor of the two, to
  raise an alert.
- **Everything that is dropped is counted** (`/q/metrics`, see RUNBOOK):
  - `binding_mqtt_inbound_dropped_messages_total` has two new reasons:
    `not_running` (commands that arrived while the Miniserver connection was
    not ready) and `send_failed` (the connection was lost at that very
    moment). Every MQTT command that does not reach the Miniserver is now
    counted there, with its reason.
  - `binding_mqtt_outbound_dropped_messages_total{reason=…}`: messages loxmq
    could not publish, because the broker was away (`not_connected`) or did
    not take them (`failed`).
  - `binding_miniserver_decoding_failures_total`: messages of the Miniserver
    that could not be read and were skipped.

### Changed

- **Fonts of the web pages.** Two families, the same on every page. The
  interface font is used for everything that is read as text — tables
  included, with their figures, dates and times. A fixed-width font is kept
  for blocks of data only: the values of the dashboard, identifiers, log
  lines and raw answers. Buttons, fields and lists no longer take the
  browser's own font.
- **A Miniserver that is switched off is noticed in about 10 seconds** (it
  took three to four minutes). A power cut, a pulled cable or a frozen
  Miniserver close nothing: the connection just goes silent. During those
  minutes the session looked established and the commands received over MQTT
  were written into the void. loxmq now watches the line itself: after 3 s
  without receiving anything it sends a WebSocket Ping — the Miniserver
  answers at once when it is there — and after 10 s of silence it ends the
  connection with close code `1006` and starts reconnecting. Two new
  settings, `loxone.miniserver.connection.ws.ping-after-silence` (`PT3S`) and
  `…ws.lost-after-silence` (`PT10S`; `PT0S` switches the watch off).
- **The keepalive only tells the Miniserver that loxmq is there.** It no
  longer decides whether the connection is alive, and
  `loxone.miniserver.connection.ws.keepalive-max-missed` is no longer used
  (still accepted, so that an installation that sets it keeps starting).
- **Reconnection after a long Miniserver outage.** The pause between two
  attempts no longer grows up to 2 hours: it stops at about 30 seconds
  (`loxone.miniserver.reconnect.max-delay`, default `PT30S`, was `PT2H`). Once
  the Miniserver is back, loxmq is too in less than a minute.
- **New setting `loxone.miniserver.reconnect.long-pause`** (default `PT2H`):
  the wait applied when the Miniserver itself asks to stay away — login blocked
  after too many failed attempts, no free connection slot. This wait used to be
  `max-delay`; if you had changed `max-delay` for that purpose, set
  `long-pause` instead.
- **Firmware update announced by the Miniserver** (close code `4007`). loxmq
  now retries after 30 seconds, then every 15 seconds, like after a restart —
  instead of waiting 2 hours.
- **New setting `loxone.miniserver.connection.ws.handshake-timeout`** (default
  `PT30S`): the longest time one connection attempt may take.
- **`POST /api/v1/disconnect` and `POST /api/v1/token/kill`** answer with one
  more field, `tokenCancelled`: `true` when the Miniserver confirmed that the
  token is cancelled. The disconnect also says in words how the cancellation
  ended (`token`), and the text of `message` after a kill is new. The fields
  that existed keep their names.
- **A manual connect or disconnect** makes the pauses start from the beginning
  again.
- **A refused login no longer stops loxmq.** With a wrong user name or
  password, loxmq tries three times and then waits for the long pause
  (2 hours by default) — trying for ever makes the Miniserver block the
  address. A disabled user is not tried again at all. In both cases loxmq
  stays up, the dashboard and the log say why
  (`The Miniserver refused the login`), and a manual connect tries again at
  once. Before, with `loxone.boot.halt-on-failure=true`, loxmq exited and the
  service manager restarted it in a loop.
- **Commands that can never be valid are refused**, the same way over MQTT and
  over the REST API: a part missing (`uuid`, `command`…), a control character
  in the address of the control, a NUL character in the value. Over MQTT the
  command is dropped as `DROP-MALFORMED` and `commands.log` gives the reason;
  the REST API answers 400. *An empty `command`, and an API SET without a
  `value`, used to be sent to the Miniserver.*
- **Identifiers in the users, groups and schedules API** must have the form of
  a Loxone identifier (hexadecimal digits and hyphens). Anything else is
  refused with 400 before any request is sent to the Miniserver.
- **A space in a name** (schedule entry, NFC tag, user, group) is sent to the
  Miniserver as `%20`, the form Loxone's documentation uses, and no longer as
  `+`.
- **Service files: no minimum systemd version any more.** The line
  `RestartMode=direct` is gone from both unit files: it changed nothing for a
  standard installation and made an older systemd log a warning. The automatic
  restart (every 45 seconds, without limit) does not depend on it, and
  `service/README.md` no longer asks for a systemd version.

### Fixed

Reliability of the connections:

- **A connection attempt could hang for ever.** When the Miniserver accepted
  the connection and then stopped answering, loxmq waited indefinitely and
  refused every new attempt. An attempt is now abandoned after 30 seconds and
  tried again.
- **Reconnection waited for the Miniserver's confirmation.** When a connection
  attempt failed during its login steps, the next attempt was only planned once
  the Miniserver had confirmed the closing of the connection. It is now planned
  at once.
- **A disconnect asked by the operator could be undone** in rare timings (a
  connection still being opened, a confirmation arriving late). A disconnect
  now always wins: nothing reconnects until you ask for it.
- **A connection could stay open after a disconnect.** When the Miniserver no
  longer answered at the moment loxmq closed its connection (Disconnect,
  Force reconnect, Kill token or a stop, on a Miniserver that was stuck or
  had just vanished), the connection stayed open on loxmq's side with nothing
  left to end it. loxmq now gives the Miniserver one second to answer and
  drops the connection in every case.
- **Keepalive sent at the wrong moment.** After a lost connection the keepalive
  timer kept running and could send its message in the middle of the
  reconnection, which could make that attempt fail. It now stops with the
  connection.
- **A lost connection counted twice** (for example a network error followed by
  a close) made the pauses grow twice as fast. Each loss now counts once.
- **Clean stop.** loxmq now closes its connection to the Miniserver properly
  when it stops.
- **"Kill token" did not know whether it had worked.** It sent the request,
  waited half a second and closed the connection without looking at what the
  Miniserver did. It now waits for the Miniserver's reaction — it closes the
  connection once the token is cancelled — and reports whether the
  cancellation was confirmed.
- **Encryption key.** The key used to encrypt commands is now generated again
  at each connection, instead of once per run.
- **Slow reconnection after a Miniserver restart or firmware update.** The
  retry rhythm meant for that case was never applied, so the pauses between
  attempts kept growing and loxmq could come back many minutes late.
- **Daily token renewal.** While the access token was being renewed, state
  changes and commands could be lost, and the Miniserver's answer could end up
  on the `command_response` topic. States and commands now keep flowing during
  the renewal, and answers about tokens are never sent to MQTT.
- **One unreadable message could cut the connection** to the Miniserver, and
  cause a reconnection loop. Such a message is now skipped.
- **A command received while loxmq was stopping** was recorded as dropped
  because of a full queue (`DROP-QUEUE-FULL`, with a warning about a flood of
  commands). It is now recorded as `DROP-NOT-RUNNING`, without the warning.
- **Broker unreachable at the very first connection.** With
  `loxone.boot.halt-on-failure=false`, loxmq could end up connected to the
  broker but publishing nothing, until restarted. It now connects fully by
  itself as soon as the broker answers.
- **After a broker outage**, states that had changed in the meantime were not
  sent. The last known value of every state is now published again when the
  broker is back. States are also always published in the order received.
- **Several daytimers or weather sources in one message** — only the first one
  was published. All of them are now.
- **Start of a session held back by two checks.** The SD-card test and the
  firmware check ran in the middle of the start of a session. Without internet
  access, the firmware check could delay the keepalive, the reading of the
  structure file and the first publications by up to 10 seconds. Both checks
  now run aside.
- **The keepalive could stop for good** after one unexpected error: the
  Miniserver then closed the connection after five minutes without a word
  from loxmq. Each round now stands alone.
- **Java version: `Error injecting LoxoneConfig` in the log.** Work started
  from a message of the Miniserver could fail with this error, on some
  start-ups, and the step concerned was then skipped. The native program was
  not affected.
- **MQTT settings that cannot be used** — for example a user name left at
  `CHANGE_ME`. The web pages answered with an error. They now work, and the
  dashboard and the log say what is wrong with the settings.
- **A profile name loxmq does not know** (a typo in `QUARKUS_PROFILE`, a
  comment left after the value) went unnoticed: the Java version started
  without the settings of `staging` or `prod`, and said nothing. A warning now
  names the profile and the ones loxmq knows. (The native program keeps the
  settings of the profile it was built with, whatever name it is given.)
- **Service not restarting after a power cut.** If the Miniserver or the broker
  took more than about two minutes to come back, systemd gave up and loxmq
  stayed stopped. It now keeps retrying every 45 seconds. *An existing
  installation needs the new service file for this: see the note at the top
  of this version.*

Security:

- **A password or an access code could end up in the log.** When a change of
  password or of access code made on the Users page failed (Miniserver not
  reachable, request refused), the log line and the error message held the
  whole address of the request: the new access code, or a value derived from
  the new password that is enough to log in as that user, together with what
  authenticates the request. Only the name of the command and the identifiers
  are written now. *If such a change ever failed on your installation, look
  for it in the log directory —*
  `grep -lE 'updateuser(pwdh|visupwdh|accesscode)/[^/ ]+/[^… ]' *.log*`
  *— delete the files it names and change the codes concerned.*
- **One entry per line in `audit.log` and `commands.log`.** A name or a command
  holding a line break could add what looked like another entry. Such
  characters are now written as visible escapes (`\n`).
- **A text of the Miniserver written whole to the log.** An answer to a
  command that is not JSON went to `warn.log` as received — on as many lines
  as it held, whatever its size. The log now gets its beginning, on one line.
- **Schedules page.** The names of the operating modes were written into the
  page without the protection the States and Commands pages have: a name
  holding `</script>` would have broken the page. The three pages now share
  one, stricter protection.

Web interface:

- **Changing the password of a user whose name holds a space** failed before
  the request left loxmq.
- **Schedules: the hint shown when the Miniserver refuses an entry** ("check
  the calendar mode and its attributes") was never displayed.
- **System page, *set date and time*.** The request could not even be built,
  because its value holds a space. It is now sent, and the value must have the
  announced form (`YYYY-MM-DD HH:MM:SS`). More generally, the value given to a
  command of that page is checked before it is used.
- **States page twice as heavy as needed.** The list of rooms, categories and
  controls was written twice into the page.
- **Logs page: the highlight of a search** went wrong on lines holding `<`,
  `>` or `&`.
- **Logs page: reading the end of a log.** To show the last lines of a file
  of up to 10 MB, loxmq loaded the whole file — every time, in a program that
  is given little memory in its Java version. The end is now read without
  loading the file, and one answer holds at most 5 000 lines and 8 MB. Two
  defects went with it: a file over 10 MB was shown with one line fewer than
  asked, and a log cut in the middle of a character (after a crash) made the
  page answer "read failed".
- **`GET /api/v1/state`** read the whole structure file of the Miniserver to
  say whether one was in the cache. It now only looks whether the file is
  there.
- **Messages ending with "null"** (`WS connect failed: null`…) now name the
  kind of failure.
- **Texts left in English.** About a hundred texts stayed in English whatever
  the language chosen, most of them on the Users page: the confirmations
  before disabling or deleting a user or a group, the status messages, the
  labels of the detail view and of the edit form. They now follow the
  language, in French, English and German. The detail view also shows the
  names you gave to the custom fields in Loxone Config, like the edit form.
- **The dashboard depended on the internet.** Its buttons relied on a script
  that your browser fetched from a public server; without internet access they
  did not work. The dashboard no longer loads anything from outside loxmq —
  like the other pages.
- **A failed action on the dashboard.** Its reason is now shown in the
  panel at the bottom of the page and stays there; the page is only
  reloaded after a success.
- **That panel was titled "Metrics".** It shows the answer of the last
  button, not metrics, and stays empty until one is pressed. It is now
  titled *Answer of the last action*.

Build and development:

- **Building the native program took twice as long as needed** — the build step
  ran twice. It now runs once.
- **Slow start in development mode** — an unused monitoring container was
  started with every `quarkus:dev`. It is now off by default.
- **A test failed on a developer machine that had a `.env` file.** The quick
  tests no longer depend on it.
- **Misleading message in development mode** — after a failed start loxmq
  announced that it had stopped, while it kept running. The message now says
  what really happens.

### Documentation

- Most documents were rewritten to be shorter and practical; INSTALL,
  CONFIGURATION and the Docker guides were corrected and keep their layout.
  The documents no longer quote the versions of the tools and libraries —
  `pom.xml` is the reference for those.
- Corrections:
  - **Kill token** closes the connection and does not reconnect by itself; you
    have to connect again (FAQ, RUNBOOK).
  - Users and groups can be fully managed from the web interface, not only
    viewed (ADMIN).
  - The two `loxone.transport.reconnection.out-of-service.*` settings currently
    have no effect (CONFIGURATION).
  - The README no longer links to a file that is not published.
  - The keepalive setting is `loxone.miniserver.connection.ws.keepalive-max-missed`;
    INSTALL and RUNBOOK gave a wrong name.
- RUNBOOK: explains the "Dropping command … not RUNNING" lines seen at
  start-up — they are expected.
- RUNBOOK: the section "session not RUNNING" was rewritten — how to find the
  step that fails, what each state means, and how loxmq reconnects by itself.
- RUNBOOK was then checked line by line against the program and corrected:
  - its commands use the HTTPS address (in the `staging` and `prod` profiles
    the other port only redirects);
  - the counter names are the ones loxmq really exposes;
  - the section on missing rights says which Loxone right each page needs;
  - also corrected: the location of the structure file cache, the owner of
    the certificate files, the value of the session-state counter.
- `service/README.md` no longer refers to files that are not published, and
  its post-install check no longer starts the program.
- **Quick install without a certificate** (INSTALL). The steps promised a
  start with no certificate at all; in fact loxmq stops at start-up when the
  two certificate files are missing, even for plain HTTP. The steps now show
  how to create a self-signed pair in one command, and the FAQ explains the
  message "cannot read the key/certificate files".
- **Comments in the settings file.** Two examples put a comment after a value
  (`QUARKUS_PROFILE=prod   # or staging`). Read by systemd, the comment becomes
  part of the value. The examples now put every comment on its own line
  (INSTALL, `service/README.md`).
- CONFIGURATION: the certificate files are set by
  `quarkus.tls.server.key-store.pem.*` (the document named a setting that does
  not exist), and `loxone.miniserver.auto-connect` was missing.
- INSTALL: the `staging` and `prod` profiles do not write their logs in JSON.
- **Profiles and the native program.** `QUARKUS_PROFILE` chooses the profile
  of the Java version only. A native program keeps the settings of the profile
  it was built with — `prod` for the published one — whatever it is given at
  start, and says so in a warning. INSTALL, CONFIGURATION, RUNBOOK,
  `service/README.md` and `.env.example` now say it.
- **README**: it presents the project again the way it did before — what
  loxmq is built for, and why — without the technical details, and puts the
  native program first.
- **New screenshots** in the README: the seven pages as they are now, in the
  light theme. Hosts, identifiers and names in them are made up.
- **What happens when a connection is lost** is now complete: how fast a
  broker that vanishes is noticed, when the broker declares loxmq gone, what
  the states on the broker are worth during a Miniserver outage, the close
  codes `4004` / `4005`, and how to count loxmq's connections on its machine
  (FAQ, RUNBOOK, ARCHITECTURE, CONFIGURATION).
- **Start-up time of the native program**: "less than a second", as measured
  on a running installation, instead of "about 50 ms" (INSTALL, NATIVE,
  `service/README.md`).

### Maintenance

- Build tools updated.
- The protocol code was checked against the documents Loxone published on
  27 November 2026 (Config 17.3).
- The weekly native test run now really tests the native program. Until now
  `./mvnw verify -Pnative,integration` built the native program and then
  skipped the integration tests without saying so; `-DskipITs=false` is no
  longer needed.
- The test that starts the packaged Java version under the `staging` and
  `prod` profiles is skipped in a native build, which packages no Java
  version.
- The tests no longer contact the internet (each run used to ask Loxone's
  update server several times).
- The integration tests now fail when the program writes an unexpected error
  to `error.log`.
- New checks read the sources and fail the build when a rule is forgotten:
  how threads are created, how the message of an error is written, the
  translations (same texts in French, English and German, every text a page
  asks for exists, no text left that no page shows), the scripts of the pages.
- Translations that no page showed any more were removed (94 texts in each
  language).
- Three large source files were split, without any change in what the
  program does: sending commands to the Miniserver has its own class, the
  management REST API is five classes instead of one (same addresses), and
  the script of the Users page is a file of its own (`/js/users.js`).
- A new test lists every address of the REST API and fails when one
  disappears, is renamed or appears unnoticed.
- New tests for what had none: the System page and its list of commands
  against the packaged program (the native one too), the SD-card self-test,
  and seven management addresses that no test called.
- The style sheets are loaded like the scripts, with an address that changes
  at each build (two of them carried a number to raise by hand).
- The build no longer prints fourteen warnings about the class files of a
  library at each compilation; they hid the warnings about loxmq's own code.
- Removed code that nothing called any more (an MQTT reconnection planner for
  Miniserver restarts). The two settings
  `loxone.transport.reconnection.out-of-service.*` still exist and still have
  no effect.

## [1.2.1] - 2026-11-27

### Fixed

- **Miniserver WebSocket connection leak on reconnect** ([#31]). Every
  reconnect opened a new Miniserver WebSocket without tearing down the previous
  one: `JdkMiniserverWebSocket.connect()` overwrote the `socket` field with the
  new connection, and `close()` only did a graceful `sendClose()` that times out
  (and was swallowed) on a half-open link — so the old TCP connection lingered
  `ESTABLISHED`. One socket leaked per reconnect until the Miniserver hit its
  connection cap ("Maximum number of active connections reached", ~30 h for a
  reporter seeing a 30-minute reconnect cadence), clearable only by a reboot.
  - `connect()` now hard-`abort()`s any lingering socket **before** opening a
    new one, so a reconnect can never leak the old connection.
  - `close()` now falls back to `abort()` when the graceful close does not
    complete, so a half-open / unresponsive link is actually torn down.
  - New `JdkMiniserverWebSocketTest` covers both guarantees.
  - Note: the periodic reconnect cadence itself is Miniserver-driven (loxmq has
    no 30-minute timer; the only periodic task is the 24 h JWT refresh) — this
    fix makes the reconnect leak-free regardless of what triggers it.

[#31]: https://github.com/quaddan/loxmq/issues/31

## [1.2.0] - 2026-11-02

### Capabilities

- **New `/system` page — run Miniserver diagnostic commands.**
  - Curated, domain-grouped catalogue: **System** `jdev/sys`, **PLC** `jdev/sps`,
    **Config/Network** `jdev/cfg`, **CAN bus** `jdev/bus` (~42 commands, FR/EN/DE).
  - Pick a command → **Send** → the Miniserver's **raw `LL` JSON reply** verbatim.
    Each is typed `read-only` / `action` / `destructive`; destructive ones
    (`logoff`, `reboot`, `sps/restart`) prompt a confirm.
  - **Save** button downloads the reply to a file named after the command
    (`.json` / `.xml` / `.txt`, inferred from the content).
  - Channel: `POST /api/v1/system-command {command}` →
    `MiniserverAdminCommandClient.sendResolvedPath` (HTTPS admin channel, any
    `jdev/`-prefixed path) → `200` / `409` NOT_RUNNING / `502`.
  - **Server-side allow-list:** `system-commands.json` is the single source of
    truth for UI *and* backend — `SystemCommandRegistry` runs a command iff it is
    listed (exact, or `<cmd>/<value>` for the parameterised `setdatetime`), so
    user / token / crypto commands are refused by construction (fail-closed, no
    regex blocklist). Catalogue sourced from the operator's own
    `docs/loxone/Loxone.postman_collection.json` + a community list (**not** the
    vendored PDFs).

- **New `/commands` page — send commands to known Loxone controls.**
  - Same room → category → control cascade as `/states`, extended with
    **sub-controls** (e.g. a `LightControllerV2`'s Dimmer / Switch outputs),
    named `Parent › Child` and addressed by their own `uuidAction` (channel
    suffix included, e.g. `…/AI2`).
  - **UUID field** doubles as filter/selector (type a control *or* state UUID →
    auto-selects the commandable control, `Unknown` in red if nothing matches)
    and as readout of the selected control's UUID.
  - Per-type **Command** picker from `control-commands.json` — **29 commandable
    types** (Switch…Window, `UpDown*`, Alarm/SmokeAlarm, `IRoomControllerV2`,
    `Central*`, …; tokens strictly from `docs/loxone/*`, matrix in
    `docs/control-command-coverage.md`) + a free-form **Custom command** (guarded:
    requires a non-empty UUID).
  - **Current-state** readout (name + formatted value + unit) seeded by
    `GET /api/v1/state/current`, kept live via the SSE stream.
  - Send: `POST /api/v1/commands {uuid, command}` →
    `SessionOrchestrator.sendCommand` builds `jdev/sps/io/<uuid>/<command>`,
    AES-encrypts and sends it **directly on the WS** (not MQTT), synchronously →
    `200` SENT / `409` NOT_RUNNING / `502` SEND_FAILED, audited in `commands.log`
    (label `rest`). New read-model `LiveStateSnapshot` / `StateSnapshotResource`.

- **Runtime kill-switch for inbound command processing.**
  - Toggle on `/commands` + `GET` / `PUT /api/v1/commands/inbound` enable/disable
    processing of **received** MQTT commands (`…/command` + `…/api`) instance-wide.
  - `InboundCommandGate` (in-memory, default enabled, resets on restart); when
    disabled, `CommandSubscriber` drops with `DROP-DISABLED` +
    `binding.mqtt.inbound.dropped{reason="disabled"}` — outbound sends unaffected.

- **Dashboard — on-demand diagnostics + fresher info.**
  - **Run SD-card test** (`POST /api/v1/sdcard/test`) and **Check firmware**
    (`POST /api/v1/firmware/check`) re-run **without restarting** — logic extracted
    into `SdCardHealthService.runSelfTest()` / `FirmwareUpdateService.runCheck()`,
    reused by both the RUNNING observer and the endpoints. Each result carries a
    *"tested / checked at"* freshness chip.
  - Session row shows a *"since"* chip (`SessionTracker.stateChangedAt()`); Token
    panel a **Created at** row (`tokenAcquiredAt()` — preserved across a same-JWT
    refresh, cleared on DISCONNECTED/CLOSED).

- **Logs — near-real-time tail + old-log management.**
  - **Incremental polling:** `GET /api/v1/logs/{name}?since=<byteOffset>` returns
    **only the appended bytes** + `X-Log-Size` (new EOF) and `X-Log-Reset` (rotation
    / truncation, or client >`RESYNC_LIMIT` = 2 MB behind → resync to a fresh tail).
  - 1 s cadence, purely client-driven → **zero backend work when the page is
    closed**, deltas instead of the whole tail.
  - **Show/hide old (rotated) logs** toggle (hidden by default) + **delete old
    logs** (`DELETE /api/v1/logs/old`, rotation backups only — an active `name.log`
    never matches) → `{deleted, freedBytes}`.

- **Resilient reconnection after a Miniserver reboot.**
  - Undocumented WS close code **4009** → `MINISERVER_OUT_OF_SERVICE` /
    `ReconnectPolicy.OUT_OF_SERVICE`: wait **30 s**, then retry every **15 s**
    (instead of the generic exponential backoff).
  - **KeepAlive missed-response watchdog** declares the link dead after repeated
    unanswered keepalives (baseline `max(armedAt, lastResponseAt)`, fixing a
    post-reconnect false-trip loop). (`LoxoneCloseCode`, `ReconnectScheduler`,
    `KeepAliveScheduler`, `SessionOrchestrator`.)

- **Inbound-command flood protection.** Received MQTT commands are dispatched on a
  **bounded single-thread executor, off the HiveMQ/Netty event loop**, so a burst
  on `…/command` can't block the transport; overflow → `DROP-QUEUE-FULL` +
  `binding.mqtt.inbound.dropped{reason="queue_full"}`.

### Changed

- **Consistent action-button palette across all management pages** — **blue** =
  neutral action (refresh, view/edit, save, reconnect, diagnostics), **green** =
  create/add (`+ New user` / `+ New group`, `Add tag`, `Add schedule`), **red** =
  destructive (disconnect, delete, reboot, delete old logs), **grey** = secondary
  (cancel). Assorted spacing/centering/wording fixes on `/commands`, `/users`,
  `/schedules`, `/logs`, dashboard.
- **`LoxApp3MetadataResolver.parse()` now recurses into `subControls`**, so a
  sub-control's states (e.g. a Dimmer's `position`) resolve to a named, formatted
  control in the live-states enrichment too — not only in the new command surface.
- `NativeReflectionConfig` gains `LoxApp3MetadataResolver.StateRef` (the per-control
  state list is serialised manually into the `/commands` page). New cache-busting
  `TemplateGlobals.cacheBust` + `?v={cacheBust}` on `i18n.js` across every page.
- i18n (FR/EN/DE) added for every new user-facing string.

### Configuration

- `loxone.miniserver.reconnect.out-of-service.initial-delay` (default `PT30S`) and
  `…retry-interval` (default `PT15S`) — the OUT_OF_SERVICE reconnect cadence.
- `loxone.miniserver.ws.keepalive-max-missed` (default `3`) — missed keepalive
  responses before the watchdog declares the connection dead.
- `loxone.transport.security.inbound-queue-capacity` (default `256`) — bound of the
  inbound-command dispatch queue.
- `quarkus.native.resources.includes` now declares `system-commands.json` so the
  `/system` page's `SystemCommandRegistry` can read its allow-list from the native
  binary (parsed as a `JsonNode` tree — no reflective DTO binding).

### Tests

- `LoxApp3MetadataResolverTest` — `computeCommandSurface` exposes sub-controls and
  lists each control's named states.
- `CommandSubscriberTest` — inbound processing disabled ⇒ a well-formed command is
  dropped, no CDI event fired.
- `LogsResourceTest` — `deleteOld` removes rotation backups but keeps active logs;
  `?since=` returns only appended bytes + EOF offset and resyncs past EOF.
- `CommandsPageIT` — new native-parity IT: `/commands` embeds the serialized command
  surface (topology + `StateRef`) and `/api/v1/state/current` serves the live value.
- Reconnection / OUT_OF_SERVICE / flood / keepalive coverage
  (`LoxoneCloseCodeTest`, `ReconnectSchedulerTest`, `KeepAliveWatchdogTest`,
  `SessionOrchestratorTest`).

### Documentation

- **New [`CONFIGURATION.md`](./CONFIGURATION.md)** — a single, exhaustive
  reference for every `loxone.*` and operator-relevant `quarkus.*` knob (default +
  env-var override + meaning, grouped by domain), mirroring `LoxoneConfig.java` +
  `application.yaml`. Linked from README / INSTALL / FAQ / CLAUDE (and fixes the
  stale "full knob list" pointer that INSTALL used to make to FAQ).
- `README.md`, `ARCHITECTURE.md`, `ADMIN.md`, `RUNBOOK.md`, `TESTS.md`, `NATIVE.md`,
  `FAQ.md`, `SECURITY.md`, `INSTALL.md` and `TODO.md` updated for the above (the new
  `/system` page, the `/commands` surface, the kill-switch, incremental logs,
  reconnection resilience). FAQ gains a *"terminate loxmq's TLS on a reverse-proxy"*
  entry; the README Capabilities list and screenshot gallery now cover all seven
  pages. Note on native parity: `-Pnative,integration` leaves `skipITs=true` (the
  `native` profile is declared after `integration` in `pom.xml` and wins) — pass
  `-DskipITs=false` to actually run the ITs against the native binary.

## [1.1.0] - 2026-06-25

### Capabilities

- **Responsive web UI.** The five management pages (dashboard, `/states`,
  `/schedules`, `/users`, `/logs`) now adapt to phones and narrow desktop
  windows. A shared `css/mobile.css` overlay (loaded after each page's inline
  styles) collapses the header and grids, shrinks buttons, makes the tab bar
  scrollable, and wraps every wide table in a horizontally scrollable
  `.table-scroll` frame so nothing overflows the viewport. Includes the iOS
  WebKit `<select>` fix (`width:100%`, since Mobile Safari sizes a `<select>`
  to its widest `<option>` and ignores `max-width`).
- **Firmware up-to-date check.** Once per session (on `MiniserverConnectedEvent`)
  the new `FirmwareUpdateService` fetches Loxone's public
  `https://update.loxone.com/updatecheck.xml`, picks the `<update>` block for
  the detected generation (`ms` for GEN1, `ms2` for GEN2), decodes the packed
  `LatestRelease` version (`17000331` → `17.0.3.31`) and compares it with the
  installed `MiniserverVersion`. The dashboard Identity panel shows a green
  *up to date* badge or a yellow *update available* badge with the newest
  version. Best-effort and isolated — the only outbound internet call in the
  otherwise LAN-only binding; any failure is swallowed and simply yields no
  badge. The Compact channel (`msc`) is not handled (a Compact is seen as
  GEN2).
- **Next token-refresh timestamp** is now displayed in the dashboard Token
  panel, just below *Expires at*.

### Changed

- **Quarkus 3.36.3 → 3.37.0** (minor bump). Stack version references synced
  across `README.md` (badge + stack table), `ARCHITECTURE.md`, `FAQ.md` and
  the `pom.xml` comments.
- **Token refresh is now anchored at `token.refresh.delay-time`.** Previously
  the refresh fired at `now + token.refresh.period`, ignoring the configured
  time-of-day (dead config). `TokenRefreshScheduler` now computes the date
  `now + period` lands on and schedules the refresh at `delay-time` that day
  (rolling to the next day if the instant has already passed), and exposes the
  next-refresh `Instant` for the dashboard.
- **Dashboard refinements:**
  - `PLAIN` / `SECURE` badges on both the Miniserver WebSocket row and the
    MQTT Protocol row (the Miniserver HTTP row already had one).
  - QoS shown as a coloured badge — green `2`, yellow `1`, red `0`.
  - *Local* rendered as a badge (green `YES` / yellow `NO`) matching the
    secure/plain colours.
  - Miniserver and MQTT host values set in **bold**; MQTT panel reordered to
    Host → Port → Protocol.
  - The red used by the `down`/error badges now matches the *Disconnect*
    buttons (`#b62324`).
  - Removed three redundant/technical rows: *Rights* (Token), *Permission*
    (Miniserver connection) and *Address* (Identity — duplicated the
    connection host).

## [1.0.2] - 2026-06-21

### Capabilities

- **Version tags now also publish a GitHub Release** with downloadable
  assets — fast-jar zip, native Linux x86-64 binary, `env.example`, the two
  systemd units and `SHA256SUMS.txt` — assembled by the same workflow that
  pushes the Docker images. Release notes are extracted from the matching
  CHANGELOG section, so write the entry before pushing the tag. (The v1.0.1
  release was assembled by hand with the same layout.)

### Changed

- **Quarkus 3.36.2 → 3.36.3** (patch bump). Stack version references synced
  across `README.md` (badge + stack table), `ARCHITECTURE.md`, `FAQ.md` and
  the `pom.xml` comments.
- **Testcontainers is no longer pinned in `pom.xml`.** The Quarkus 3.36.x
  BOM now manages it (resolves to 2.0.5), so the explicit
  `<testcontainers.version>` property and the dependency `<version>` were
  removed — a single BOM bump now carries the test-only dependency.
- Build plugin `spotless-maven-plugin` 3.6.0 → 3.7.0.
- Docker docs: the plain-broker (no-TLS) example now uses `ws` on `8083`
  (WebSocket without TLS — the baked `wss` default minus encryption, keeping
  the `/mqtt` path) instead of raw `tcp` on `1883`, consistently across
  `docker/README.md`, `docker-compose.published.yml` and `docker/DOCKERHUB.md`.

## [1.0.1] - 2026-06-12

### Capabilities

- **Published container images for third-party users — on Docker Hub.**
  Images live at [`quaddan/loxmq`](https://hub.docker.com/r/quaddan/loxmq):
  `:native` / `:<version>-native` — GraalVM native binary on
  `debian:13-slim`, non-root uid 185, ~175 MB, `linux/amd64`; and `:jvm` /
  `:<version>-jvm` (alias `:latest`) — Temurin 25 fast-jar, ~360 MB,
  multi-arch `amd64`+`arm64` (Raspberry Pi, ARM NAS) when built by the
  release workflow. End users pull and run via the new
  `docker-compose.published.yml` (pull, not build) — see `docker/README.md`.
  The two recipes behind the published images (`docker/Dockerfile.jvm`,
  `docker/Dockerfile.debian`) are committed for auditability and
  self-builds; the dev/UBI variants stay local.
- **`.github/workflows/release.yml` now targets Docker Hub** (was GHCR,
  where nothing had ever been published): same semver tag scheme via
  `docker/metadata-action`, multi-arch `:jvm` via QEMU, plus a final job
  that syncs the Hub repository description from the new
  `docker/DOCKERHUB.md`. Requires the `DOCKERHUB_USERNAME` /
  `DOCKERHUB_TOKEN` Actions secrets.
- **Dependabot quality-of-life.** Minor+patch Maven bumps now arrive as one
  grouped PR (majors stay separate for individual review); all GitHub
  Actions bumps are grouped too. A new
  `.github/workflows/dependabot-auto-merge.yml` auto-merges patch/minor and
  Actions PRs once CI is green — requires "Allow auto-merge" plus branch
  protection on the CI check; delete the file to review every dependency PR
  by hand.

### Configuration

- `loxone.miniserver.app.id` and `app.info` are now overridable per
  deployment in the `prod` profile via `LOXONE_MINISERVER_APP_ID` /
  `LOXONE_MINISERVER_APP_INFO`, so users set their own instance id without
  editing baked YAML. New keys documented in `.env.example`.
- Optional runtime config override: mount `./config/application.yaml` onto
  `/work/config` (Quarkus external config dir) to tweak runtime keys.

### Changed

- **Quarkus config resources renamed `.yml` → `.yaml`** — the base file,
  the three profile overlays and the test overlay. Every reference was
  updated to match: docs, Javadoc, and the operator-facing
  `UserAuthService` error message that still told the operator to edit
  `application.yml`.

### Documentation

- `docker/README.md` — registry switched to Docker Hub, direct `curl` URLs
  for the two run files, measured image sizes, and two findings from
  smoke-testing the published images: **plain-TCP broker** overrides for a
  LAN Mosquitto (`LOXONE_TRANSPORT_CONNECTION_PROTOCOL=tcp` +
  `LOXONE_TRANSPORT_CONNECTION_SECURE=false`, both runtime keys) and a
  *"container restarting in a loop?"* section explaining the fail-fast boot
  (`Boot N/3 ✗` → exit 1 → Docker restarts;
  `LOXONE_BOOT_HALT_ON_FAILURE=false` keeps it up for dashboard recovery).
- `README.md` — Docker Pulls badge; the Docker section points at Docker
  Hub. `INSTALL.md` §8 — same registry switch and measured sizes.

[1.4.0]: https://github.com/quaddan/loxmq/compare/v1.3.1...v1.4.0
[1.3.1]: https://github.com/quaddan/loxmq/compare/v1.3.0...v1.3.1
[1.3.0]: https://github.com/quaddan/loxmq/compare/v1.2.1...v1.3.0
[1.2.1]: https://github.com/quaddan/loxmq/compare/v1.2.0...v1.2.1
[1.2.0]: https://github.com/quaddan/loxmq/compare/v1.1.0...v1.2.0
[1.1.0]: https://github.com/quaddan/loxmq/compare/v1.0.2...v1.1.0
[1.0.2]: https://github.com/quaddan/loxmq/compare/v1.0.1...v1.0.2
[1.0.1]: https://github.com/quaddan/loxmq/compare/v1.0.0...v1.0.1
