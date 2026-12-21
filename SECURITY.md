<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# Security

What `loxmq` protects, what it does not, and how to report a problem.

---

## The most important point: there is no login

The web interface and the REST API have **no user name and no password**.
Anyone who can reach the loxmq address can:

- switch your devices (send commands to the Miniserver),
- create, change and delete Miniserver users,
- choose which devices Home Assistant creates from your broker, with their
  buttons and switches (the Home Assistant page),
- read the logs.

This is a deliberate choice: loxmq is built for a **trusted home network**.

**What you must do**

- Keep loxmq reachable only from your home network or through a VPN.
- If you need access from outside, put it behind a reverse proxy that asks for
  a login.
- Never forward the loxmq port from your internet router.

## What is protected

| Topic | Protection |
|---|---|
| **Passwords** | Never stored in the repository or inside the program. They are read at start-up from environment variables or from a private file. Base64 encoding only hides them from a casual look — protect the file with file permissions. |
| **Connection to the Miniserver** | Encrypted when the Miniserver has a valid certificate. Commands are additionally encrypted the way Loxone requires, with a key that is generated again at each connection. If there is no valid certificate, loxmq falls back to an unencrypted connection and shows it on the dashboard. |
| **Messages received from the Miniserver** | Before each message the Miniserver announces what it is and how large it will be. loxmq checks every message against that announcement before it does anything with it: one that does not match is not decoded and not acted upon. A message cannot grow without limit in memory. See `loxone.miniserver.header-check` and `loxone.miniserver.connection.ws.max-message-bytes`. |
| **Access token of the Miniserver** | Kept in memory only: never written to a file or to a log, never published on MQTT. The pages and the REST answers show when it expires, never the token itself. Renewed once a day. Cancelled on the Miniserver when loxmq stops and when you press Disconnect (`loxone.miniserver.security.token.kill-on-close`). |
| **Connection to the broker** | Encrypted when you enable it (`loxone.transport.connection.secure=true`). |
| **The web interface** | Served over HTTPS in the `staging` and `prod` profiles, with your own certificate. |
| **Commands received on MQTT** | Retained, oversized and malformed messages are ignored. A flood of commands is limited by a short queue. Processing can be paused at any time from the `/commands` page. |
| **Diagnostic commands (`/system`)** | Only commands from a fixed list can run. Commands about users, tokens or encryption are not in the list. |
| **Log files** | Only log files in the log directory can be read or deleted through the web interface. |
| **Changes to users and groups** | Each one is written to `audit.log`. |
| **Passwords and access codes set from the Users page** | Never written to a log file or to an error message: when a request to the Miniserver fails, only the name of the command is shown. `audit.log` records that a change was made, not the value. |

## What leaves your network

One thing only: once per connection to the Miniserver (and when you press the
button), loxmq asks Loxone's public update server which firmware is the latest,
to tell you whether yours is up to date. Nothing about your installation is
sent with that request (no serial number, no version, no user name), and the
answer is checked over a fully verified encrypted connection.

The web pages themselves load nothing from the internet: their scripts, styles
and images all come from loxmq.

If you want nothing at all to leave your network, set
`loxone.miniserver.firmware-check.automatic=false`
(`LOXONE_MINISERVER_FIRMWARE_CHECK_AUTOMATIC=false`): loxmq then only asks
when you press the button. loxmq works the same without that check; the
firmware indicator simply stays empty.

## What to keep in mind

- Anyone who can **publish on your MQTT broker** can send commands to the
  Miniserver through loxmq. Protect the broker with accounts and access rules.
  Anyone who can publish under the Home Assistant discovery prefix can also
  make Home Assistant create devices: keep that right for loxmq.
- The option `tls-skip-hostname-verification` weakens the check of the
  Miniserver certificate. Use it only when you reach the Miniserver by its
  address instead of its name, and switch it off once the certificate matches.
- The Loxone account used by loxmq needs wide rights (it manages users and
  schedules). Give it a strong password and use it for loxmq only.

## Dependency checks

The libraries loxmq is built on are scanned regularly for known
vulnerabilities, and a release is made when a fix is needed. To run the scan
yourself:

```bash
./mvnw -DskipTests package
docker run --rm -v "$(pwd):/scan:ro" aquasec/trivy:latest fs \
    --severity HIGH,CRITICAL \
    --skip-dirs target/quarkus-app,.git,docs,images,certs \
    --scanners vuln /scan
```

---

## Reporting a vulnerability

**Please do not open a public issue for a security problem.** Use one of these
private channels:

1. **Preferred** — on GitHub, open the repository's **Security** tab and click
   *Report a vulnerability*.
2. **Or by email** — write to **`dev.quaddan@gmail.com`** with the subject
   `[SECURITY] loxmq — <short title>`. Say which version is affected and how
   to reproduce the problem.

What happens next:

- You get an acknowledgement within **7 days**.
- A first assessment follows within **14 days**.
- A fix and a public advisory are published within **90 days**, sooner if the
  problem is being exploited.
- You are credited in the advisory unless you prefer not to be.

Only the latest `1.x` release receives security fixes — please upgrade before
reporting.

A vulnerability in a library that loxmq uses should be reported to that
library's own project, unless the way loxmq uses it creates a new problem.
