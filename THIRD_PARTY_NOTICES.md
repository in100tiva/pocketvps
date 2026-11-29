# Third-party notices

PocketVPS's own source code is licensed under the [Apache License 2.0](LICENSE). The APK also bundles
the following third-party binaries, each under its own license. They are separate executables or
libraries loaded by them; PocketVPS runs them as child processes.

| Component | Version | Files in the APK | License | Source |
|---|---|---|---|---|
| PRoot (Termux fork) | 5.1.107.102 | `lib/<abi>/libproot.so`, `libproot-loader.so`, `libproot-loader32.so` | GPL-2.0-or-later | https://github.com/termux/proot · build recipe: https://github.com/termux/termux-packages/tree/master/packages/proot |
| talloc | 2.5.0 | `lib/<abi>/libtalloc.so` | LGPL-3.0-or-later | https://talloc.samba.org · build recipe: https://github.com/termux/termux-packages/tree/master/packages/libtalloc |
| libandroid-shmem | 0.7 | `lib/<abi>/libandroid-shmem.so` | BSD-3-Clause | https://github.com/termux/libandroid-shmem |
| Go runtime and standard library | see `pty/go.mod` | `lib/<abi>/libpvpty.so` (built from [`pty/`](pty)) | BSD-3-Clause | https://go.dev/LICENSE |

## Where the binaries come from, and what was changed

The PRoot, talloc and libandroid-shmem binaries are the official Termux packages for `aarch64`,
`arm` and `x86_64`, downloaded from `https://packages.termux.dev/apt/termux-main/pool/main/`.

The only modification is made by [`tools/patch_elf.py`](tools/patch_elf.py). It rewrites two strings
in the dynamic section of `libproot.so`, so the binary loads its libraries from its own directory
inside the APK:
- `DT_RUNPATH` `/data/data/com.termux/files/usr/lib` → `$ORIGIN`
- `DT_NEEDED` `libtalloc.so.2` → `libtalloc.so`

No code was changed. The complete corresponding source code of PRoot and talloc is available at the
links above, at the versions listed. If you need a copy of that source and cannot obtain it there,
open an issue in this repository and we will provide it, as required by the GPL-2.0 and LGPL-3.0.

## Not bundled

The PocketVPS app downloads container images (for example from Docker Hub) only when you ask it to.
Those images are not part of PocketVPS, and each carries its own licenses. The same goes for the
optional tools referenced in [`deploy/harness`](deploy/harness): DeepSeek Harness (MIT), Obscura
(Apache-2.0) and cloudflared (Apache-2.0).
