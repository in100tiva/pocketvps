# DeepSeek Harness on your phone, reachable from anywhere

Runs [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) (`dsh web`) in a PocketVPS container. The default model is `deepseek/deepseek-v4.1-flash-1017` through [OpenRouter](https://openrouter.ai), and the agent's browser is [Obscura](https://github.com/h4ckf0r0day/obscura), connected over MCP. It goes public through a Cloudflare Tunnel with Cloudflare Access login in front.

```
browser (anywhere) ─HTTPS─▶ Cloudflare Access (login) ─▶ Tunnel ─▶ phone: cloudflared ─▶ 127.0.0.1:3080 dsh web
                                                                             ├─ obscura-live (MCP proxy) ─▶ obscura mcp
                                                                             └─ OpenRouter (outbound)
```

Tested on a Galaxy A07 (Android 16, arm64, no KVM), November 2026:
- **dsh:** 0.2.2-rc.5 on `node:24-slim` uses about 460 MB of RAM and 1.3 GB of disk.
- **Obscura:** 0.2.7 aarch64 renders pages in 0.8–1.9 s using 25–31 MB.

## Security choices (read first)

- **Login in front:** the harness runs AI-generated commands, and the project says it has not been security-audited. So it **never** listens outside `127.0.0.1`. The only way in is the tunnel, with **Cloudflare Access** in front.
- **No Landlock/bwrap:** these don't exist under proot on Android. `pv-runner.sh` runs the agent's commands inside the container, without that extra sandbox.
  - The boundary is the container's rootfs, which is not a strong security boundary: processes run as the PocketVPS app user.
  - To turn the shell off, remove the `id: sandbox` block from `cordis.patch.yml`.
- **Secrets:** the OpenRouter key and the tunnel token only travel as environment variables. They never go into a file in this repo or into a log.
- **Privacy:** dsh telemetry is off (`DSH_TELEMETRY_DISABLED=1`).

## Setup

You need:
- the docker CLI pointed at your phone (see the main README);
- an OpenRouter API key;
- a domain on Cloudflare.

1. **Create the container and install dsh + Obscura** once:
   ```sh
   docker run -d --name harness-setup -v dsh-home:/root node:24-slim sleep 3600
   docker exec harness-setup sh -c 'cd /root && npm install --no-audit --no-fund @deepseek-ai/dsh'
   # Obscura aarch64 release (Apache-2.0): https://github.com/h4ckf0r0day/obscura/releases
   docker exec harness-setup sh -c 'mkdir -p /root/obscura && cd /root/obscura && node -e "fetch(process.argv[1]).then(r=>r.arrayBuffer()).then(b=>require(\"fs\").writeFileSync(\"o.tgz\",Buffer.from(b)))" https://github.com/h4ckf0r0day/obscura/releases/download/v0.2.7/obscura-aarch64-linux.tar.gz && tar xzf o.tgz && rm o.tgz'
   docker rm -f harness-setup
   ```
2. **Create the tunnel and the Access app** with the [public-domain guide](../../README.md#public-domain-for-any-service), using two hostnames:
   - `harness.example.com` → `http://127.0.0.1:3080`
   - `live.example.com` → `http://127.0.0.1:3090` (the agent's live browser view, below)
3. **Start everything** with both secrets in the environment:
   ```powershell
   $env:OPENROUTER_API_KEY = "..."; $env:TUNNEL_TOKEN = "..."
   .\deploy\harness\up.ps1 -Phone 192.168.0.50 -PublicHost harness.example.com
   ```
   With [KeyHybrid](https://github.com/in100tiva/KeyHybrid), the keys stay out of your shell history:
   ```powershell
   kh run --env OPENROUTER_API_KEY=openrouter --env TUNNEL_TOKEN=cloudflare-tunnel -- powershell -File deploy\harness\up.ps1 -Phone 192.168.0.50 -PublicHost harness.example.com
   ```
   The script prints `https://harness.example.com/?token=…`. Open it once and the browser keeps a session cookie. The same link shows in the app under **Services → harness → See activity**.

`TUNNEL_TOKEN` takes either the bare token (`eyJ…`) or the whole command copied from the Cloudflare dashboard (`cloudflared service install eyJ…`). The script keeps only the last word.

## Watching the agent's browser live

Obscura gives every CDP connection its own V8 isolates, so a second client can never watch the agent's pages.

`obscura-live/proxy.mjs` sits on the agent's own MCP connection instead:
- **Transparent to the agent:** the agent sees the same 38 tools.
- **Captures:** after every page-changing action (navigate, click, type, scroll, switch tab…) it takes a `browser_screenshot` in the same session.
- **Live page:** it publishes the result at `127.0.0.1:3090` (SSE + latest PNG).
- **Privacy:** text the agent types into fields is masked in the action log.

To use it, open `https://live.example.com` once in a normal tab so Access sets its cookie. Then, in the harness, go to **right sidebar → + → Browser** and open that URL.

Two notes:
- **Separate hostname:** the harness sidebar refuses its own host ("cannot open the DSH app itself"), hence the extra `live.` subdomain.
- **One frame per action:** it is not continuous video, because Obscura renders on demand.

## Default skills and reply style

`up.ps1` also runs `install-skills.ps1`, which clones the repositories listed in `skills.txt` (latest commit, needs `git` on the PC) into `/root/.dsh/skills`. The agent loads each skill when a task needs it, with no restart:

- [ponytail](https://github.com/DietrichGebert/ponytail) and its review, audit and debt skills
- [i-have-adhd](https://github.com/ayghri/i-have-adhd)
- [impeccable](https://github.com/pbakaus/impeccable), [modern-web-guidance](https://github.com/GoogleChrome/modern-web-guidance)
- [open-code-review](https://github.com/alibaba/open-code-review), [img2threejs](https://github.com/img2threejs/img2threejs)

It also writes `/root/.dsh/AGENTS.md`, which every new chat reads: `AGENTS.header.md` followed by the full ponytail and i-have-adhd rules, so those two shape every reply without being called. impeccable's launcher downloads its engine with `curl` or `wget`, which `node:24-slim` lacks, so `impeccable-engine.mjs` pre-installs it with Node's `fetch`, checked against the skill's `engine-checksums.txt`. Edit `skills.txt` or `AGENTS.header.md` (Portuguese by default) to change them. To update the skills alone, run `.\deploy\harness\install-skills.ps1` with `DOCKER_HOST` pointing at the phone. To skip them, pass `-SkipSkills` to `up.ps1`.

## Files

| File | Role |
|---|---|
| `cordis.patch.yml` | `web` profile: OpenRouter provider, default model, shell runner, Obscura over MCP, Browser sidebar |
| `start-harness.sh` | entrypoint: `dsh web --host 127.0.0.1 --port 3080` (+ `--public-url` / `--trusted-host`) |
| `pv-runner.sh` | sandbox runner: drops the bwrap profile and runs the command in the container |
| `up.ps1` | copies the files above into the volume and (re)creates `harness` and `tunnel` |
| `install-skills.ps1`, `skills.txt`, `AGENTS.header.md`, `impeccable-engine.mjs` | default skills and the always-on reply rules |
| `tunnel-up.ps1` | starts `cloudflared` from `TUNNEL_TOKEN` (bare token or the dashboard command) |
| `obscura-live/` | MCP proxy + live view of the agent's browser |
