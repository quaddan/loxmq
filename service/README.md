# systemd deployment — `loxmq-{jvm,native}.service`

Two unit files that exclude each other (reciprocal `Conflicts=`):

| Unit | What it runs | When to use it |
|---|---|---|
| `loxmq-native.service` | the native program (`/opt/loxmq/loxmq`) | **Recommended.** Starts in less than a second, uses about 50–80 MB of memory, needs no Java. |
| `loxmq-jvm.service`    | the Java version (`/opt/loxmq/quarkus-app/quarkus-run.jar`) | On ARM, or when you want Java's diagnostic tools (a flight recording is always on, the heap is set in `ExecStart`). |

This document describes the units and how to install them. The complete
step-by-step installation is in [INSTALL.md §7](../INSTALL.md#7-deploy-to-production);
what to do when something goes wrong is in [RUNBOOK.md](../RUNBOOK.md).

> ⚠️ **Never enable both units at the same time.** Both listen on the same
> port and publish the same `…/status` message. `Conflicts=` makes
> `systemctl start <unit>` stop the other one, but enable only the one you
> use, to avoid surprises when the machine boots.

---

## 1. Machine prerequisites

| Item | Detail |
|---|---|
| User | `loxmq:loxmq`, created with `adduser --system --group --no-create-home loxmq` |
| Java | Java version of the program: a Java runtime at `/usr/bin/java` (version required: see `pom.xml`). Native program: none. |
| Certificate | `fullchain.pem` and `privkey.pem` in `/opt/loxmq/certs/` (see §4). Needed to start, even if you only serve plain HTTP; a self-signed pair is enough — see *Quick install, B* in [INSTALL.md](../INSTALL.md#quick-install--prebuilt-native-binary). |
| Network | The Loxone Miniserver and an MQTT v5 broker must be reachable. |

### Resource footprint

Figures in steady state, for one Miniserver and one broker. Sizes on disk were
measured on the 1.0.0 release; keep some headroom for the logs.

| Resource | Native program | Java version |
|---|---|---|
| **Memory used by the process** | ~50–80 MB | ~250–320 MB — bounded by the unit: 128 MB heap + 96 MB metaspace + 64 MB code cache + 32 MB direct memory |
| **Memory to give the machine** (container / virtual machine) | 128 MB minimum · **256 MB** recommended | 384 MB minimum · **512 MB** recommended |
| **Disk — program** | ~94 MB — one file under `/opt/loxmq/` | ~45 MB — `/opt/loxmq/quarkus-app/` |
| **Disk — Java runtime** | none | ~340–380 MB for a full development kit, ~50–150 MB for a reduced runtime |
| **Disk — data** (`/var/lib/loxmq`) | structure file cache (a few KB–MB) + log files | the same, **plus** a flight recording capped at 200 MB (`maxsize=200M` in the unit) |
| **Disk — to plan for** | **≈ 256 MB** plus the logs | **≈ 700 MB – 1 GB** plus the logs |

The log files can grow to about 3 GB before the oldest ones are removed — see
*The disk is full* in [RUNBOOK.md](../RUNBOOK.md).

The processor load is negligible in steady state: **one virtual processor** is
plenty for both forms.

---

## 2. Filesystem layout

```
/opt/loxmq/                             read-only for the service
├── loxmq                               native program
├── quarkus-app/                        Java version
│   ├── quarkus-run.jar
│   ├── app/
│   ├── lib/
│   └── quarkus/
└── certs/                              owner root:loxmq, mode 0750
    ├── fullchain.pem                   owner root:loxmq, mode 0640
    └── privkey.pem                     owner root:loxmq, mode 0640

/var/lib/loxmq/                         owner loxmq:loxmq, mode 0750 — the only writable tree
├── logs/                               log files
├── cache/                              structure file of the Miniserver
├── data/                               Home Assistant discovery selections and declarations
└── jfr/                                flight recording (Java version only)

/etc/loxmq/
└── env                                 owner root:loxmq, mode 0640
```

Creation:

```bash
sudo adduser --system --group --no-create-home loxmq

sudo install -d -o loxmq -g loxmq -m 0750 /opt/loxmq /var/lib/loxmq \
     /var/lib/loxmq/logs /var/lib/loxmq/cache /var/lib/loxmq/data /var/lib/loxmq/jfr
sudo install -d -o root  -g loxmq -m 0750 /opt/loxmq/certs /etc/loxmq
```

---

## 3. Env file

`/etc/loxmq/env` holds the profile, the addresses and the passwords. It is
never stored in git.

```env
# The profile. Native program: the one it was built with (see below).
# Java version: prod or staging.
QUARKUS_PROFILE=prod

# Where the Miniserver and the broker are:
MINISERVER_HOST=miniserver.example.com
MINISERVER_PORT=443
MQTT_BROKER_HOST=broker.example.com
MQTT_BROKER_PORT=8084

# MQTT broker account (Base64-encoded)
LOXONE_TRANSPORT_SECURITY_CREDENTIALS_USER=<base64-encoded-username>
LOXONE_TRANSPORT_SECURITY_CREDENTIALS_PASSWORD=<base64-encoded-password>

# Loxone user account loxmq logs in with (Base64-encoded)
LOXONE_MINISERVER_AUTH_USER=<base64-encoded-username>
LOXONE_MINISERVER_AUTH_PASSWORD=<base64-encoded-password>
```

Use `prod` or `staging` exactly — not `production`: there are no settings
under that name. loxmq writes a warning at start-up when the profile is not
one of its own.

This line chooses the profile of the **Java version** only. The **native
program** keeps the settings of the profile it was built with — `prod` for
the published one — whatever is written here; when the two names differ, a
warning at start-up says so.

Write comments on their own lines, as above: systemd takes everything after
`=` as the value, a `#` and what follows included.

To encode a value in Base64:

```bash
echo -n 'my_password' | base64
```

See `.env.example` at the root of the repository for every variable, and
[SECURITY.md](../SECURITY.md) for what to protect.

Permissions:

```bash
sudo chown root:loxmq /etc/loxmq/env
sudo chmod 0640 /etc/loxmq/env
```

---

## 4. Certificates

**Default layout:** the two certificate files sit beside the program, in
`/opt/loxmq/certs/`, with owner `root:loxmq` and mode `0640`. The `loxmq`
user only needs to read them.

```bash
sudo install -o root -g loxmq -m 0640 fullchain.pem /opt/loxmq/certs/fullchain.pem
sudo install -o root -g loxmq -m 0640 privkey.pem   /opt/loxmq/certs/privkey.pem
```

### Renewal

loxmq re-reads the two files every hour and applies a new certificate
**without a restart** (`quarkus.tls.server.reload-period` in
`application-staging.yaml` / `application-prod.yaml`). So a renewal is only a
copy of the new files, with the same names, owner and mode.

Example, from a machine that renews the certificate for several hosts:

```bash
#!/bin/sh
SRC="/etc/letsencrypt/live/example.com"
HOST="loxmq.example.com"
DEST="/opt/loxmq/certs"

rsync -av --chown=root:loxmq --chmod=0640 \
    "$SRC/fullchain.pem" "$SRC/privkey.pem" \
    "$HOST:$DEST/"
```

### Certificate renewed on the loxmq machine itself

If certbot runs on the same machine and keeps the certificate in
`/etc/letsencrypt/live/<domain>/`, point loxmq at that folder instead of
copying the files:

```bash
# In /etc/loxmq/env
LOXONE_CERT_DIR=/etc/letsencrypt/live/example.com
```

In that case the `loxmq` user must be able to read the folder — for example
through a group:

```bash
sudo addgroup --system ssl-cert
sudo adduser loxmq ssl-cert
sudo chgrp -R ssl-cert /etc/letsencrypt/live/ /etc/letsencrypt/archive/
sudo chmod -R g+rX     /etc/letsencrypt/live/ /etc/letsencrypt/archive/
```

(Add a certbot `--deploy-hook` that restores these permissions at each
renewal.)

---

## 5. Putting the program in place

### Variant A — native program (recommended)

Download the released program as described in *Quick install* of
[INSTALL.md](../INSTALL.md#quick-install--prebuilt-native-binary), or build it:

```bash
# Built inside a container — nothing else to install.
./mvnw -DskipTests -Pnative -Dquarkus.profile=prod -Dquarkus.native.container-build=true package

scp target/loxmq-1.4.0-runner prod:/opt/loxmq/loxmq
ssh prod 'sudo chown loxmq:loxmq /opt/loxmq/loxmq && sudo chmod 0755 /opt/loxmq/loxmq'
```

### Variant B — Java version

```bash
./mvnw -DskipTests -Dquarkus.profile=prod package

rsync -av target/quarkus-app/ prod:/opt/loxmq/quarkus-app/
ssh prod 'sudo chown -R loxmq:loxmq /opt/loxmq/quarkus-app/'
```

The `ExecStart` of `loxmq-jvm.service` already points to
`quarkus-app/quarkus-run.jar`.

Both variants can be present on the machine; only one unit is enabled (§6).

---

## 6. Installing a unit

### 6.1 Native program

```bash
sudo cp service/loxmq-native.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now loxmq-native.service     # start now, and at each boot
```

### 6.2 Java version

```bash
sudo cp service/loxmq-jvm.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now loxmq-jvm.service
```

Then check that loxmq answers — see
[INSTALL.md §7.6](../INSTALL.md#76-verify-the-deployment).

### 6.3 Switching from one to the other

`Conflicts=` means that starting one unit stops the other. `enable` is
independent, so switch both:

```bash
# Switch to the native program
sudo systemctl disable loxmq-jvm.service
sudo systemctl enable  loxmq-native.service
sudo systemctl restart loxmq-native.service    # stops -jvm, starts -native
```

### 6.4 Checking the unit files

```bash
systemctl cat loxmq-jvm.service
systemctl cat loxmq-native.service
systemd-analyze verify /etc/systemd/system/loxmq-{jvm,native}.service
# → exit 0 expected for each
```

### 6.5 Where the units make loxmq write

The service can only write under `/var/lib/loxmq` (`ProtectSystem=strict`;
`/opt` is read-only for it). Both units set the following variables:

| Variable | Points to | Used for |
|---|---|---|
| `LOG_DIR`   | `/var/lib/loxmq/logs`  | every log file |
| `LOXMQ_DATA_DIR` | `/var/lib/loxmq/data` | persistent Home Assistant selections |
| `CACHE_DIR` | `/var/lib/loxmq/cache` | `loxone.miniserver.cache.directory` |

If you write your own unit, keep these variables. Without them loxmq tries
to write under `/opt/loxmq/`, which it may not: the log files are not written
and the structure file is downloaded again at every start.

### 6.6 What happens when loxmq cannot start

Both units restart the program **every 45 seconds, with no limit**
(`Restart=on-failure`, `RestartSec=45s`, `StartLimitIntervalSec=0`). After a
power cut, for example, loxmq may start before the Miniserver or the broker
answers: it stops, and systemd starts it again until it works.

One case is different: when the Miniserver **refuses the login** (wrong user
name or password, disabled user, a user that needs a login code or has to set
a new password), loxmq does not stop. Restarted every 45 seconds it would
repeat the refused login until the Miniserver blocks it. It stays up, the
dashboard shows the reason, and `journalctl` has a line starting with
`Boot 3/3 ✗ The Miniserver refused the login`, which says why. Correct what
it names — `/etc/loxmq/env` for the credentials — then
`sudo systemctl restart loxmq-native.service`.

---

## 7. Post-install checks

```bash
# The user exists
id loxmq

# The env file is readable by loxmq, and by nobody else
sudo -u loxmq cat /etc/loxmq/env > /dev/null && echo OK
sudo -u nobody cat /etc/loxmq/env 2>&1 | grep -q denied && echo "perms OK"

# The certificate is readable by loxmq
sudo -u loxmq head -c 1 /opt/loxmq/certs/privkey.pem > /dev/null && echo OK

# The cache and the logs are writable
for d in cache logs; do
    sudo -u loxmq touch /var/lib/loxmq/$d/.write-probe && \
        sudo -u loxmq rm /var/lib/loxmq/$d/.write-probe && echo "$d OK"
done

# The native program can be run by loxmq
sudo -u loxmq test -x /opt/loxmq/loxmq && echo OK
```

If all the checks pass, the machine is ready: start the service (§6).

---

## 8. Updating to a new version

A version is two things: the program **and the service file that comes with
it**. Install both each time. The service file rarely changes — but when it
does, the program alone does not bring the change.

```bash
V=1.4.0                      # the release you downloaded (INSTALL.md, Quick install)

sudo systemctl stop loxmq-native.service
sudo install -o loxmq -g loxmq -m 0755 "loxmq-$V-linux-amd64" /opt/loxmq/loxmq
sudo cp loxmq-native.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl start loxmq-native.service
```

For the Java version, replace `/opt/loxmq/quarkus-app/` (§5, variant B) and
use `loxmq-jvm.service`. Then run the checks of §7.

Your settings in `/etc/loxmq/env` are kept. A setting you had written into
the service file itself is lost when the file is replaced: put it in a
drop-in (`sudo systemctl edit loxmq-native.service`), which a new service
file leaves alone.

> **Coming from a version before 1.3.0: the new service file is required.**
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

---

## 9. Uninstall

```bash
# Stop and disable both (no error if one is not installed)
sudo systemctl stop    loxmq-jvm.service    loxmq-native.service    2>/dev/null
sudo systemctl disable loxmq-jvm.service    loxmq-native.service    2>/dev/null

# Remove the unit files
sudo rm -f /etc/systemd/system/loxmq-jvm.service \
           /etc/systemd/system/loxmq-native.service

sudo systemctl daemon-reload
```

The program, the cache and the settings stay in place. Delete them by hand if
you want to remove everything (`/opt/loxmq/`, `/var/lib/loxmq/`,
`/etc/loxmq/`).
