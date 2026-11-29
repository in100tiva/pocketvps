# Security

## What PocketVPS protects, and what it doesn't

- **The API requires a token.** Every request to the Docker API (`:2375`) must carry `X-PocketVPS-Token`, compared in constant time. The token is random (128 bits), is generated on first launch, and stays in the app's private storage.
- **The API listens on loopback by default.** It listens on `127.0.0.1` only. "Allow access over Wi‑Fi" opens it to your local network, still with the token. **Never** port-forward `2375` to the internet. To publish a service, use a tunnel with a login in front (see the README).
- **The USB tunnel stays local.** Its device side (`:2376`) listens on `127.0.0.1` only, and the token still applies.
- **No isolation between containers.** There are no Linux namespaces or cgroups on an unrooted phone, so every container, and every process inside one, runs as the PocketVPS app user. A container can read the other containers' files and the app's data, including the API token. Only run images you trust. PocketVPS is a personal server, not a multi-tenant one.
- **Image integrity is checked.** Every downloaded blob is verified against its sha256 digest. Archive extraction rejects `..` paths and resolves symlinked parents inside the container root.

## Reporting a vulnerability

Please report it privately through [GitHub Security Advisories](https://github.com/in100tiva/pocketvps/security/advisories/new), not in a public issue. We'll reply within a week.
