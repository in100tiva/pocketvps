<div align="center">

# PocketVPS

**Turn any Android phone into a small Docker server: no root, no KVM, no virtualization.**

[Download the APK](https://github.com/in100tiva/pocketvps/releases/latest) · [Português](README.pt-BR.md) · [Third-party licenses](THIRD_PARTY_NOTICES.md)

<img src="docs/preview.png" alt="PocketVPS app: the server home screen, a service's controls and the new service form" width="100%">

</div>

PocketVPS runs real Docker images (Alpine, Debian, Python, Node…) on an ordinary Android phone and exposes a Docker-compatible API. You can manage it from the app's own screen, or from your computer with the official `docker` and `docker compose` CLIs.

It needs no root, no `/dev/kvm` and no hypervisor: containers run in user space through [PRoot](https://github.com/termux/proot). That makes it usable on cheap phones whose kernels have no virtualization at all.

## What you can do with it

- **Self-host small services on an old phone:** a website, an API, a bot, a cron job, a dashboard.
- **Run `docker run`, `docker exec -it`, `docker cp`, `docker logs -f`** and **`docker compose up`** against your phone.
- **Keep services up 24/7:** containers restart on crash and come back after a reboot.
- **Publish a service on your own domain** with a free Cloudflare Tunnel (see [Public domain for any service](#public-domain-for-any-service)).

Verified with the official Docker CLI 29 and Docker Compose v5 on a Samsung Galaxy A07 (Android 16, arm64, no KVM).

## Install

1. **Download** `PocketVPS-<version>.apk` from the [latest release](https://github.com/in100tiva/pocketvps/releases/latest) on your phone.
2. **Allow installs from your browser** when Android asks. Play Protect may warn because the app targets an older Android API; see [why](#why-targetsdk-28).
3. **Open PocketVPS.** The server starts by itself and stays on as a foreground service.
4. **Tap "Keep running"** so Android doesn't stop it when the screen is off.
5. **Only on Android 12 or newer**, run this once from a computer with `adb`. It stops Android from killing long-running background processes:
   ```sh
   adb shell settings put global settings_enable_monitor_phantom_procs false
   ```

Supported: Android 8.0+ on arm64, armv7 or x86_64.

## Use it from the phone

| Your server | A service | New service |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home.png" alt="Home screen with two services running" width="240"> | <img src="docs/screenshots/service.png" alt="Service panel: stop, activity, terminal, delete" width="240"> | <img src="docs/screenshots/new-service.png" alt="Form to create a service from an image" width="240"> |

- **Services:** create a service from a ready-made image (for example `python:3.13-slim`), with an optional command. You can turn it on or off, see its activity (logs), open a terminal inside it, or delete it.
- **Downloaded:** images already on the phone.
- **Allow access over Wi-Fi:** lets other devices on your network use the API.

## Use it from your computer

1. In the app, tap **Connect the PC** and copy the **Docker configuration** into `~/.docker/config.json` on your computer:
   ```json
   { "HttpHeaders": { "X-PocketVPS-Token": "<token shown in the app>" } }
   ```
   Every request must carry this token. Keep it private.
2. Point the CLI at the phone:
   - **Over Wi-Fi:** turn on **Allow access over Wi-Fi** in the app and use `DOCKER_HOST=tcp://<phone-ip>:2375`.
   - **Over USB:** run [`pvtunnel`](https://github.com/in100tiva/pocketvps/releases/latest) on the computer and use `DOCKER_HOST=tcp://127.0.0.1:2375`. Plain `adb forward` drops output after a TCP half-close, and `pvtunnel` fixes that.
3. Use Docker as usual:
   ```sh
   docker run -d --name web --restart always -p 8080:8080 python:3-alpine python -m http.server 8080
   docker logs -f web
   docker exec -it web sh
   docker compose up -d
   ```
   Then open `http://<phone-ip>:8080` from any device on the same Wi-Fi.

## Public domain for any service

Your phone is usually behind a router or a carrier NAT, so it has no public IP. A **Cloudflare Tunnel** solves that: a small connector on the phone opens an *outbound* connection to Cloudflare, which then serves your domain over HTTPS. You don't need to open a port, and it's free. **Cloudflare Access (Zero Trust)** can add a login screen in front of anything that shouldn't be public.

You need a Cloudflare account with your domain on it.

1. **Create a tunnel.** In [one.dash.cloudflare.com](https://one.dash.cloudflare.com), go to **Networks → Tunnels → Create a tunnel → Cloudflared** and give it a name (e.g. `pocketvps`). Copy the **token**: the long text after `--token` (or `service install`) in the install command.
2. **Run the connector on the phone**, as a container that comes back after reboots. Put the token in an environment variable, so it doesn't land in your shell history:
   ```sh
   export TUNNEL_TOKEN=eyJ...        # PowerShell: $env:TUNNEL_TOKEN = "eyJ..."
   docker run -d --name tunnel --restart always -e TUNNEL_TOKEN cloudflare/cloudflared:latest tunnel --no-autoupdate run
   ```
   The dashboard shows the tunnel as **Healthy** once the phone connects.
3. **Publish a hostname.** In the tunnel's **Routes → Add route → Published application**, set:
   - **Hostname:** a subdomain such as `app.example.com`.
   - **Service:** `http://127.0.0.1:<port>`, the port your container listens on.

   All PocketVPS containers share the phone's network, so the target is always `127.0.0.1`. Add one route per service. One tunnel serves them all, and routes are matched top to bottom.
4. **Protect it (optional, recommended for admin panels and AI agents).** Go to **Zero Trust → Access → Applications → Add → Self-hosted**:
   - add the same hostname;
   - create a policy with **Action: Allow** and **Include → Emails** set to your address.

   Visitors then get a Cloudflare login (a one-time code by email) before reaching your service. As of November 2026, Cloudflare asks for a payment method even on the free Zero Trust plan ($0 for up to 50 users).

   If you add Access to a hostname that is already public, add it **before** creating the route, so the service is never exposed unprotected.

Tips:
- **Ports:** use ports **≥ 1024**. Android doesn't let apps bind below that.
- **WebSockets and SSE:** they work through the tunnel.
- **Several apps:** one Access application can cover several hostnames.

A complete worked example is [`deploy/harness`](deploy/harness): an AI agent (DeepSeek Harness + the Obscura browser), published at `harness.example.com` behind Access, with a live view of the agent's browser.

## Honest limits

- **No isolation between containers:** there are no namespaces or cgroups, and everything runs as the app's user. There are no CPU/RAM limits either. This is a **personal** server, not a multi-tenant one.
- **Host networking only:** `-p` is accepted and ignored, because services listen directly on the phone's ports (≥ 1024).
- **Speed:** CPU runs at near-native speed. Heavy I/O and syscall-heavy work is slower, because every syscall goes through ptrace.
- **Disk:** each container gets its own extracted copy of the image (there is no overlayfs).
- **Not supported:** `docker build`, `:ro` volumes, `docker cp -a`, and the compose `ports:` key (ignored).
- **Some images won't run:** anything that needs real kernel features (systemd, iptables, Docker-in-Docker, mounting filesystems) doesn't work.

### Why targetSdk 28

Since Android 10, apps that target API 29+ cannot execute files from their own data folder. That is exactly how PRoot runs a container's programs. PocketVPS therefore targets API 28, as Termux does outside the Play Store. That's why it ships as an APK here rather than on Google Play.

## How it works

```
docker CLI / app UI ──HTTP + token──▶ DockerApi (Kotlin, :2375)          pvtunnel (USB, half-close safe)
                                          │
                                       Engine ── Registry (OCI pull, sha256-verified) ── Docker Hub / ghcr / quay
                                          │
                              TarLayer (layers + whiteouts → one rootfs per container)
                                          │
                     libproot.so (ptrace, fake root) ──▶ container processes   libpvpty.so (real TTY for -it)
```

- **Pulls:** OCI Distribution with bearer-token auth (RFC 6750), multi-arch index selection for the phone's architecture, and every blob verified by sha256.
- **Layers:** tar/gzip with PAX/GNU long names, symlinks, hardlinks and whiteouts. Every write is confined to the container's rootfs, with path-traversal and symlink-escape protection.
- **Docker Engine API v1.41 subset:**
  - **Containers:** create/start/stop/kill/restart/rm, wait, attach, exec, resize, logs, rename, archive (`docker cp`);
  - **Images:** list, pull, remove;
  - **Volumes and networks:** volumes, networks (DNS via `/etc/hosts`), events, filters, labels;
  - **Healthchecks.** With the label `pocketvps.autoheal=true`, a container that turns unhealthy is restarted by its restart policy (Docker never does this on its own).
- **Always on:** foreground service with a wake lock, restart policies with backoff, and autostart on boot.
- **Memory guard:** when RAM runs low, the heaviest helper process (a headless browser, a build) is ended before Android kills the whole app. A container's main process is never touched.

## Build from source

Requirements:
- JDK 17+;
- Android SDK (platform 35, build-tools 34);
- Go 1.22+, only to rebuild the PTY helper or `pvtunnel`.

```sh
./gradlew testDebugUnitTest assembleRelease          # APK in app/build/outputs/apk/release/
go build -C tools/pvtunnel -o pvtunnel .             # USB tunnel for your computer
pwsh tools/build_pty.ps1                             # rebuilds app/src/main/jniLibs/*/libpvpty.so
```

To sign a release build, set `PV_KEYSTORE`, `PV_KEYSTORE_PASSWORD`, `PV_KEY_ALIAS` and `PV_KEY_PASSWORD`. Without them, the build uses the debug key. Releases are built and signed by the [release workflow](.github/workflows/release.yml).

Tests:
- **Unit:** tar round-trips, path traversal, filters and labels, PAX, image references, healthcheck parsing.
- **On a device:** `tools/hijacktest` replays the docker CLI's interactive flows (`run -it`, `exec -i/-it`, `run --rm`), and `tools/smoke.ps1` checks the API end to end.

## Project layout

| Path | What |
|---|---|
| `app/` | Android app: engine, Docker API, UI, foreground service |
| `pty/` | `libpvpty.so`: tiny Go helper that gives containers a real terminal |
| `tools/pvtunnel/` | USB tunnel for the computer, which keeps TCP half-close working over `adb` |
| `tools/hijacktest/`, `tools/smoke.ps1` | device tests |
| `tools/patch_elf.py` | makes the Termux PRoot binary load its libraries from the APK |
| `deploy/harness/` | example: DeepSeek Harness + Obscura published with Cloudflare Tunnel and Access |

## Security

Read [SECURITY.md](SECURITY.md) before exposing the API outside your phone.

## License

[Apache-2.0](LICENSE) for PocketVPS's own code. The bundled PRoot (GPL-2.0), talloc (LGPL-3.0) and libandroid-shmem (BSD-3-Clause) keep their licenses. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
