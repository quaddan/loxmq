<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# Using the web interface

A guide to the eight pages of `loxmq`. Open them in a browser at the address
of your installation (for example `https://loxmq.example.com:8443/`).

At the top right of every page you can switch the **language** (French /
English / German) and the **theme** (light / dark). Both choices are remembered
by your browser.

Button colours mean the same thing everywhere: **green** creates or connects,
**blue** is a neutral action, **red** deletes or stops, **grey** is secondary.

> There is no login: anyone who can open these pages can use them. See
> [SECURITY.md](./SECURITY.md).

---

## Dashboard — `/`

The dashboard answers one question: *is everything connected?*

- **Miniserver** — the state of the connection (`RUNNING` means all good), the
  Miniserver identity, the access token and when it will next be renewed, and
  the response time of the last keep-alive.
- **MQTT** — whether the broker is connected, and since when; whether loxmq is
  subscribed to the command topics — when the broker refuses, its answer is
  shown next to it, and commands cannot arrive.
- **SD card** and **firmware** — the result of the last check, with a button to
  run each check again now. The firmware check asks the Miniserver for its
  version, then Loxone's update server on the internet for the latest one; it
  runs at each connection to the Miniserver unless you set
  `loxone.miniserver.firmware-check.automatic=false`. After updating the
  Miniserver, the check shows the new version without restarting loxmq.

The action buttons let you connect, disconnect or reconnect each side and
renew the token.

- **Disconnect** closes the connection and keeps it closed: loxmq does not
  reconnect by itself after a disconnection you asked for. It first asks the
  Miniserver to cancel its access token, so that no valid token is left
  behind. Press **Connect** (or **Force reconnect**) to bring it back.
- **Force reconnect** closes the connection and logs in again at once. The
  token is not cancelled.
- **Kill token** cancels the token on the Miniserver and closes the
  connection; it stays closed until you press **Connect** again, which logs in
  from scratch. It cancels the token even when
  `loxone.miniserver.security.token.kill-on-close` is `false`.

The answer shown under the buttons (*Answer of the last action*) says whether
the Miniserver confirmed the cancellation (`tokenCancelled`). The connection
is closed either way.

When loxmq stops, it cancels its token the same way before it closes the
connection.

A connection that is lost for any other reason (Miniserver restart, network
cut) comes back by itself.

The page updates by itself when something changes.

## Live states — `/states`

Shows the Miniserver states as they change.

- Filter by **type**, **room**, **category** or **name**.
- Each line shows the latest value and a small history curve.

If the lists are empty, the connection to the Miniserver is probably not
`RUNNING` — check the dashboard.

## Commands — `/commands`

Send a command to a Loxone control.

1. Choose the control with the **room → category → control** lists. Controls
   that belong to a bigger block (for example the individual outputs of a
   lighting controller) are listed too.
2. Or paste an identifier in the **UUID** field. It accepts the identifier of a
   control *or* of one of its states (the kind you see in MQTT topics); the
   matching control is selected for you. An unknown identifier is shown in red.
3. Choose a command from the list offered for that kind of control, or type
   your own in **Custom command** (only the command itself, for example `on`
   — not the full Loxone path).
4. Press **Send**.

> **A click acts on the real device immediately.** There is no confirmation.

**Current state** shows the live values of the selected control, so you can
see the effect of your command.

The switch at the top of the page **pauses the processing of commands received
from MQTT**. While it is off, those commands are ignored (and logged). It comes
back on by itself when loxmq restarts.

## Home Assistant — `/home-assistant`

Lets Home Assistant create devices by itself for the Loxone equipment you
choose (MQTT discovery). It is off until you switch it on here.

**Before you start**

- Home Assistant's MQTT integration is connected to the same broker, with
  discovery on.
- loxmq publishes each state on its own topic (`loxone.transport.mode` =
  `SINGLE`), decodes the numeric states (type 2 in
  `loxone.miniserver.states-to-decode`) and has its last will on
  (`loxone.transport.topics.will.enable`). These are the defaults; the page
  says which one is missing. Colour lights, lighting moods, Tracker logs and
  the doors and windows of a WindowMonitor also need the text states (type 3).
- The broker lets loxmq publish retained messages under
  `<prefix>/device/+/config`.

**Publishing equipment**

1. Tick **Enable discovery**.
2. Check the **Discovery prefix**: it must be the one Home Assistant listens to
   (`homeassistant` unless you changed it). The note under the field says
   which environment you are editing; leave the field empty to use the
   configured prefix.
3. Tick the equipment. Filter by room, type, controller or **Statuses**, or
   search; **Checked only** shows your selection, changes not applied yet
   included. Expand a name to see the entities and MQTT topics it will create.
4. Read the preview of what will be added, updated or removed, then click
   **Apply**. **Cancel** goes back to the saved selection.

A row shows **Published to broker** once the broker has confirmed it. A row
that cannot be selected says why — for example a security code is needed, or
a state is missing. Unticking a row and applying removes the device from Home
Assistant; disabling discovery removes them all and keeps your selection for
later. Applying while the broker is away saves the selection: it is published
at the next connection. Changing the prefix moves the descriptions to the new
one (set Home Assistant to the same prefix); the devices keep their identity.

**What you get**

| Loxone | In Home Assistant |
|---|---|
| `InfoOnlyAnalog`, `InfoOnlyDigital` | A sensor. A digital one can be shown as a window. |
| `Switch` | A switch. |
| `Dimmer` | A light. On restores the last brightness; the slider sets it. |
| `ColorPickerV2` | A light with brightness and white temperature, plus colour for `Rgb` and `Lumitech` channels. Needs type 3. Usable once its first colour has arrived after a connection. |
| `LightControllerV2` | One scene per lighting mood. Needs type 3. |
| `Jalousie` | A cover with open, close, stop and its position. Slatted blinds with a slat state of their own also get a tilt slider. |
| `Gate` | A garage door, gate or door with its opening percentage, and open, stop, close. |
| `IRoomControllerV2` | Heating-only or cooling-only rooms: a thermostat with the room temperature, the comfort temperature (half-degree steps) and Heat or Cool (automatic) / Off, plus a sensor for the temperature actually aimed at. What Loxone logic drives cannot be changed from Home Assistant. |
| `Meter` | One device with the readings the meter has: power, energy, reverse counter, totals per day, week, month, year. |
| `WindowMonitor` | One device with how many doors and windows are open, closed, tilted, offline, locked, unlocked; with type 3, one sensor per door or window. |
| `Daytimer`, `IRCV2Daytimer` | The output or temperature profile and the operating mode; buttons to activate a pending entry and to stop an override. |
| `AlarmClock` | Its states, countdowns and next alarm; snooze and dismiss buttons. |
| `Tracker` | The number of entries, with the entries themselves as an attribute. Needs type 3. |
| `NfcCodeTouch` | Reader status, authentication mode and last access; one button per named access output — check those names before selecting the reader. |
| `EFM` | Production, grid and storage power, prices, carbon intensity, and the power of its root nodes. |
| `Slider` | A number control with the Loxone minimum, maximum and step (read-only when they are incomplete). |
| `Pushbutton` | A press button and its active state. |
| `CentralGate`, `CentralJalousie`, `CentralLightController` | One button per group action: open, close, stop; raise, lower, shade, automatic shading on or off, stop; lights on, reset. Loxone decides which members move. |

Equipment that needs a security code is only read: switches, lights, lighting
moods, covers, gates, thermostats and central controls are then not offered,
and the types from `Daytimer` to `Pushbutton` show their states without
buttons. Timetables and alarm times are edited in Loxone.

To hide this page, set `loxone.management.home-assistant-page-visible=false`
and restart loxmq. The same settings are reachable over REST:
`GET` / `PUT /api/v1/home-assistant`. Back up the data directory (see
[CONFIGURATION.md](CONFIGURATION.md#home-assistant-discovery-storage)).
## Schedules — `/schedules`

Edit the Miniserver's operating-mode calendar (holidays, seasons, special
days) without opening Loxone Config. You can add, change and delete entries.

An entry can be defined as: a date every year, a number of days before or
after Easter, a one-off period, a period every year, or a day of the week.

## Users — `/users`

Manage the Miniserver's users and groups: create, edit, disable, delete, put
a user in a group or take them out, change a password, a visualisation
password or an access code, and add or remove an NFC tag.

loxmq refuses to disable an administrator account, to avoid locking yourself
out.

**Reading the user list**

- The **State** label says how the account is set up: always active, disabled,
  active until a date, active from a date, or active between two dates.
- The **Validity** column gives the dates.
- The **colour** of the label tells you what is true right now:

| Colour | Meaning                                                          |
|--------|------------------------------------------------------------------|
| green  | active now                                                       |
| amber  | not active yet (the start date is in the future)                 |
| red    | expired — or the dates are incomplete on the Miniserver          |
| grey   | disabled                                                         |

Hover over a label to read the details.

**Groups** — the *Members* cell first shows "loading…" while the details of
each user are fetched, then the members, or "no members". A red `?` means the
details of a user could not be read: hover over it for the reason, and look at
`error.log` on the Logs page.

The page refreshes every 30 seconds (untick **auto 30s** to stop that). It
never refreshes while you have a form open.

Every change you make here is recorded in `audit.log`.

## Logs — `/logs`

Read the log files without logging in to the server.

| File              | Content                                                    |
|-------------------|------------------------------------------------------------|
| `application.log` | everything                                                 |
| `warn.log`        | warnings only                                              |
| `error.log`       | errors only                                                |
| `commands.log`    | what happened to every command (sent, ignored, and why)    |
| `audit.log`       | changes made to users and groups                           |

- **Lines** — how many of the last lines are shown: 500 by default, 5 000 at
  most. One answer is also limited to 8 MB: with very long lines you may get
  fewer lines than asked, the oldest ones being left out.
- **Minimum level** — `WARN+` shows warnings *and* errors.
- **auto (1s)** — follows the file live. If you scroll up to read, the page
  stops jumping to the bottom until you scroll back down.
- **Show old logs** reveals the archived files; **Delete old logs** removes
  them. The current files are never deleted.

## System — `/system`

Ask the Miniserver a diagnostic question and read its raw answer. Choose a
command from the list — grouped into **System**, **PLC**, **Configuration /
Network** and **CAN bus** — and press **Send**. **Save** stores the answer in a
file.

Each command is marked:

- **read-only** — safe, it only reads information;
- **action** — has a harmless effect;
- **destructive** — for example restarting the Miniserver. These ask for a
  confirmation.

> On a Miniserver that runs a real home, think twice before using the
> destructive commands (restart, log off, set date and time).

Only the commands of this list can be run; you cannot type your own here.
