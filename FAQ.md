<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# FAQ

Short answers to common questions. For a step-by-step installation see
[INSTALL.md](./INSTALL.md); when something is broken see
[RUNBOOK.md](./RUNBOOK.md).

In the examples, replace `https://localhost:8443` with the address of your
loxmq. `-k` tells `curl` to accept a certificate it cannot verify.

---

## Getting started

### What do I need?

- A Loxone Miniserver and a user account on it for loxmq — one that logs in
  with its password alone (see *Can the loxmq user have Multi-Factor
  Authentication?* below).
- An MQTT broker that speaks **MQTT v5** (for example FlashMQ, Mosquitto, EMQX
  or HiveMQ, with MQTT v5 enabled).
- A machine to run loxmq on: Linux, or anything that runs Docker.

### What is the "app id" and must I change it?

Yes — choose your own before the first start. It is a unique identifier of
your installation (`LOXONE_MINISERVER_APP_ID`). It is used:

- in every MQTT topic: `iot/loxmq/<app-id>/…`;
- as the name loxmq gives to the broker and to the Miniserver;
- as the name of its cache folder.

Two loxmq with the same app id would overwrite each other's messages. Create
one with:

```bash
uuidgen
```

### How do I change a setting?

Every setting can be given as an environment variable: write the name in
capitals and replace dots and dashes with underscores.

| Setting                             | Environment variable                |
|-------------------------------------|-------------------------------------|
| `loxone.miniserver.connection.host` | `LOXONE_MINISERVER_CONNECTION_HOST` |
| `loxone.boot.halt-on-failure`       | `LOXONE_BOOT_HALT_ON_FAILURE`       |
| `loxone.management.default-theme`   | `LOXONE_MANAGEMENT_DEFAULT_THEME`   |

All settings are listed in [CONFIGURATION.md](./CONFIGURATION.md).

### I set the default theme to dark but my browser still shows light

The default theme only applies to a browser that has never chosen a theme.
Once you have clicked the ☀️ / 🌙 button, your browser remembers your own
choice and keeps it. Open the page in a private window to see the default.

---

## Certificates and HTTPS

### Can I put loxmq behind a reverse proxy?

Yes. Either loxmq serves HTTPS itself with your certificate
([INSTALL.md](./INSTALL.md)), or a reverse proxy (nginx, Caddy, Traefik…)
holds the certificate and forwards to loxmq in plain HTTP. Do one or the
other, not both. To make loxmq serve plain HTTP, see *Quick install, B* in
[INSTALL.md](./INSTALL.md#quick-install--prebuilt-native-binary).

With a reverse proxy, two things matter:

- Switch off response buffering for `/api/v1/state/stream` (nginx:
  `proxy_buffering off;`) and allow long connections — otherwise the live
  updates of the dashboard stop.
- Keep the plain-HTTP port of loxmq reachable only from the proxy.

A reverse proxy is also the place to add a login, since loxmq has none.

### How do I install my own certificate on the Miniserver?

In Loxone Config: **Settings → Network → Certificates → Upload Certificate**,
then give the certificate chain and the private key. This must be repeated
each time the certificate is renewed. It cannot be done by copying a file to
the Miniserver.

### Why does loxmq not connect to the Miniserver over HTTPS?

Check these three points in order:

1. **Wrong port.** The Miniserver listens for HTTP on port 80 and for HTTPS on
   port 443. If you use port 443, also set
   `loxone.miniserver.connection.bootstrap-prefer-secure=true`.
2. **The name does not match the certificate.** Without your own certificate,
   the Miniserver presents one issued for its Loxone cloud name. If you reach
   it under another name you get *"No subject alternative DNS name
   matching…"*. Quick fix on a home network:
   `loxone.miniserver.connection.tls-skip-hostname-verification=true`. Clean
   fix: install your own certificate on the Miniserver, then set that option
   back to `false`.
3. **The name points to the wrong machine.** Check with
   `getent hosts <miniserver-name>`.

To see which certificate the Miniserver presents:

```bash
echo | openssl s_client -connect <host>:443 -servername <host> 2>/dev/null \
    | openssl x509 -noout -subject -issuer -ext subjectAltName
```

### My browser says "Not secure" although my certificate is valid

You opened loxmq by its IP address. A certificate is issued for a name: open
loxmq by a name covered by the certificate, and set
`loxone.management.public-host` to that name.

---

## MQTT

### What does loxmq publish, and in which format?

See the topic tables in the [README](./README.md#mqtt-topics).

To look at it yourself:

```bash
mosquitto_sub -h <broker> -p 1883 -t 'iot/loxmq/<app-id>/#' -v
```

or use a graphical tool such as MQTT Explorer.

### How do I know, in Home Assistant, whether the Miniserver is connected?

loxmq publishes it on `…/miniserver_status` (retained):
`{"connected": true, "since": "…"}`, or `{"connected": false, "since": "…",
"reason": "…"}`. `connected` is `true` while the session with the Miniserver
is established. A Miniserver that is switched off makes it `false` about 10
seconds later. `since` is the moment of the change, in local time with its
offset from UTC (`2026-11-30T13:39:24+01:00`).

One more thing has to be watched: loxmq itself. If it stops abruptly it
cannot publish anything, and `miniserver_status` stays as it was — but the
broker then sets `…/status` to `offline`: at once when the program is killed,
about a minute and a half later when its machine loses its power or its
network (one and a half times
`loxone.transport.connection.keepalive-interval`). In Home Assistant both fit
in one sensor, with `status` as its availability:

```yaml
mqtt:
  binary_sensor:
    - name: "Loxone Miniserver"
      device_class: connectivity
      state_topic: "iot/loxmq/<app-id>/miniserver_status"
      value_template: "{{ 'ON' if value_json.connected else 'OFF' }}"
      json_attributes_topic: "iot/loxmq/<app-id>/miniserver_status"
      availability_topic: "iot/loxmq/<app-id>/status"
```

- `on` — the Miniserver is connected;
- `off` — loxmq runs but has no session with the Miniserver; the attribute
  `reason` says why;
- `unavailable` — loxmq is stopped, or cut off from the broker.

Raise your alert on `off` or `unavailable` held for a minute and a half or
so: a reconnection that takes a second, or a restart of the Miniserver (a
little over a minute), then does not trigger it.

### Can Home Assistant create the Loxone devices by itself?

Yes, for the equipment you choose: open the **Home Assistant** page, tick
**Enable discovery**, tick the equipment and click **Apply**. Home Assistant
then creates the devices by itself (MQTT discovery), with their commands, and
shows them unavailable while loxmq or the Miniserver is offline. Renaming a
control in Loxone Config keeps the device. The prefix on the page must be the
one Home Assistant listens to (`homeassistant` by default). The steps and the
list of supported equipment are in [ADMIN.md](./ADMIN.md#home-assistant--home-assistant);
if nothing appears, see RUNBOOK 3.14.

### My command is ignored — "Retained message dropped"

You published the command with the **retain** flag. loxmq ignores retained
commands on purpose: the broker would replay them at every reconnection and
your device would switch again and again. Publish commands without retain.

To remove a retained command left on the broker, publish an empty retained
message on the same topic:

```bash
mosquitto_pub -h <broker> -p 1883 -t 'iot/loxmq/<app-id>/command' -r -n
```

### At start-up the log shows "Dropping command … not RUNNING"

Normal. loxmq listens for commands as soon as the broker is connected, a few
moments before the connection to the Miniserver is ready. Commands that
arrive in between are dropped. It only needs attention if it continues long
after the start — see [RUNBOOK.md](./RUNBOOK.md).

### The broker refuses the connection — "NOT_AUTHORIZED"

The broker does not accept the user name or password.

```bash
echo "<base64 value from your settings>" | base64 -d      # what loxmq sends
mosquitto_pub -h <broker> -p 1883 -u "<user>" -P "<password>" -t test -m hello -d
```

Also check that the user exists on the broker, that its access rules allow
`iot/loxmq/<app-id>/#`, and that no other program uses the same app id.

### Commands do not arrive although the broker is connected — "No subscription to …"

The broker accepted loxmq but refuses its subscription to the command topics:
its access rules do not let the user subscribe to `iot/loxmq/<app-id>/command`
(and `…/api`). The dashboard shows **Subscribed to commands: NO** with the
answer of the broker. Allow it on the broker: loxmq asks again every 30
seconds, no restart needed. More in
[RUNBOOK.md](./RUNBOOK.md#311-commands-sent-on-mqtt-do-not-reach-the-miniserver).

### The connection drops right after it is established

Check that the broker really speaks MQTT v5 — loxmq does not fall back to
older versions:

```bash
mosquitto_pub -V 5 -h <broker> -p 1883 -t test -m hello -d
```

If this fails while `-V 311` works, enable MQTT v5 on the broker.

### The broker is off or cannot be reached. What does loxmq do?

It keeps its connection to the Miniserver and reconnects to the broker by
itself, with pauses that grow up to two minutes.

- A broker that stops, or whose connection breaks, is noticed at once. One
  that vanishes without closing anything — its machine lost its power, the
  network is cut — is noticed after two minutes at most (twice
  `loxone.transport.connection.keepalive-interval`).
- What the Miniserver sends in the meantime is not published later. Once
  reconnected, loxmq publishes the last value of every state again, with its
  status and the information about the Miniserver.
- Commands published while loxmq is away from the broker are lost: the broker
  keeps nothing for it.

---

## Web interface

Each page is described in [ADMIN.md](./ADMIN.md).

### What does "Connect to Miniserver" do?

Two steps: it first asks the Miniserver who it is, then opens the connection
and logs in. If the first step fails, the second is not tried; the message
tells you which step failed.

### The Miniserver lost its power. How long until loxmq notices?

About 10 seconds. A Miniserver that is switched off or unplugged closes
nothing — the connection just goes silent — so loxmq watches the line: after
3 seconds without receiving anything it asks the Miniserver for a sign of
life (a WebSocket Ping), and after 10 seconds of silence it ends the
connection and starts reconnecting. The dashboard then shows the session as
disconnected, and the commands received over MQTT are refused and recorded
as such instead of being sent into the void. Both spans can be changed
(`loxone.miniserver.connection.ws.ping-after-silence` and
`.lost-after-silence`).

### The Miniserver was off or restarted. When does loxmq come back?

By itself — you have nothing to do.

- After a **restart or a firmware update** announced by the Miniserver, loxmq
  waits 30 seconds, then tries every 15 seconds.
- After any **other loss** (power cut, network cut), it retries with pauses
  that grow up to about 30 seconds. So it is back less than a minute after
  the Miniserver.

Press **Force reconnect** on the dashboard if you do not want to wait.

Some cases wait for you: a disconnection that *you* asked for, and a login
that the Miniserver refuses for a reason only a person can lift — the loxmq
user was disabled, it needs a login code, or it has to set a new password.
They stay down until you press **Connect**.

### Can the loxmq user have Multi-Factor Authentication?

No. Since version 17.2 a Miniserver can ask a user for a login code that it
sends by e-mail. loxmq runs unattended: it cannot enter a code. When the
Miniserver asks for one, loxmq says so (`needs a login code` on the dashboard
and in the log) and stops trying — otherwise the Miniserver would send a new
code by e-mail every time the previous one has expired.

Give loxmq a user account of its own, without Multi-Factor Authentication.
Look at the groups of that user too: a group can require it for all its
members. Then press **Connect**.

The same goes for a user that has to set a new password before its next login
(version 17.3): loxmq says `has to set a new password first` and waits. Set
the new password on the Miniserver, give it to loxmq and restart it.

### Why is "Refresh token" greyed out?

There is no token to renew: loxmq is not connected yet, or you disconnected,
or the last login failed. Press **Connect to Miniserver** first.

### What is the difference between "Refresh token" and "Kill token"?

- **Refresh** extends the life of the current token. The connection stays up.
  loxmq does this by itself once a day.
- **Kill** cancels the token on the Miniserver and closes the connection.
  Press **Connect** afterwards to log in from scratch — useful after changing
  the password of the loxmq account.

### When does loxmq cancel its access token?

When it will not use it again: when loxmq stops, and when you press
**Disconnect** (or **Kill token**). It asks the Miniserver to cancel the
token, waits a moment for the answer — two seconds at most — and closes the
connection. The answer of the button says whether the Miniserver confirmed
(`tokenCancelled`), and why not when it did not. A cancellation that failed
is also written to `warn.log`.

It cannot cancel the token of a connection that was lost (network cut,
Miniserver restart, loxmq killed): there is no connection left to ask on.
After a lost connection loxmq logs in again by itself.

To leave the token alone when loxmq stops or disconnects, set
`loxone.miniserver.security.token.kill-on-close=false`: it then expires on
its own. **Kill token** still cancels it.

### How do I send a command without the web page?

```bash
# This acts on a real device.
curl -X POST -k -H 'Content-Type: application/json' \
     -d '{"uuid":"<control uuid>","command":"on"}' \
     https://localhost:8443/api/v1/commands
```

The answer is `200` when sent, `409` when the Miniserver is not connected,
`502` when sending failed.

### How do I pause the commands coming from MQTT?

Use the switch at the top of the Commands page, or:

```bash
curl -X PUT -k -H 'Content-Type: application/json' \
     -d '{"enabled":false}' https://localhost:8443/api/v1/commands/inbound
```

Commands sent from the web page still work. The pause ends when loxmq
restarts.

### How do I run the SD-card test or the firmware check again?

Use the buttons on the dashboard, or:

```bash
curl -X POST -k https://localhost:8443/api/v1/sdcard/test
curl -X POST -k https://localhost:8443/api/v1/firmware/check
```

### How do I delete old log files?

Use **Delete old logs** on the Logs page, or:

```bash
curl -X DELETE -k https://localhost:8443/api/v1/logs/old
```

Only archived files are removed, never the current ones.

### How do I force a completely new login to the Miniserver?

```bash
curl -X POST -k https://localhost:8443/api/v1/token/kill
curl -X POST -k https://localhost:8443/api/v1/connect
```

The first call cancels the token on the Miniserver and closes the connection;
the second one logs in from scratch, with a new token.

---

## Start-up problems

### "Port 8080 seems to be in use by another process"

Another program — often a previous loxmq that did not stop — holds the port.

```bash
sudo ss -tlnp | grep :8080      # find the process number
kill <PID>
```

### "cannot read the key/certificate files"

loxmq reads `fullchain.pem` and `privkey.pem` when it starts, even if you only
use plain HTTP. One of them is missing, or the user that runs loxmq may not
read it. A self-signed pair is enough: see *Quick install, B* in
[INSTALL.md](./INSTALL.md#quick-install--prebuilt-native-binary), and
[§7.3](./INSTALL.md#73-tls-certificates) for the owner and the permissions.

### "Boot 2/3 ✗ Bootstrap failed", followed by "HTTP connect timed out"

loxmq cannot reach the Miniserver. Test from the same machine:

```bash
curl -sv http://<host>:<port>/jdev/cfg/apiKey | head -5
```

If this also times out, the address is wrong or something blocks the network.
With the default settings loxmq stops after a failed start and the service
manager starts it again a little later, until the Miniserver answers.

### "Boot 2/3 ✗ Bootstrap failed", followed by "header parser received no bytes"

loxmq speaks plain HTTP to the HTTPS port of the Miniserver. Use port 80, or
set `loxone.miniserver.connection.bootstrap-prefer-secure=true`.

### "SSLHandshakeException: No subject alternative DNS name matching…"

The name you use does not match the Miniserver certificate — see *Why does
loxmq not connect to the Miniserver over HTTPS?* above.

---

## Still stuck?

- Something is broken in a running installation → [RUNBOOK.md](./RUNBOOK.md).
- You think it is a bug, or you have an idea →
  [open an issue](https://github.com/quaddan/loxmq/issues).
