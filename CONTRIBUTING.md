# Contributing

Thanks for helping! A few ground rules keep PocketVPS small and dependable.

- **Open an issue first** for anything bigger than a bug fix, so we can agree on the approach.
- **Keep it dependency-free.** The app uses only the Android framework and the Kotlin standard library. Please don't add AndroidX or third-party libraries without discussing it first.
- **Test what you change.** Pure logic (tar, filters, parsing…) gets a unit test in `app/src/test`. Docker API behavior should be checked against the official CLI or with `tools/hijacktest`, and the PR should say which device and Android version you used.
- **Mind the security boundaries.** Archive extraction must stay confined to the rootfs, the API must keep requiring the token, and secrets must never be logged.
- **Style:** follow the surrounding code; Kotlin official style (`kotlin.code.style=official`).

Run before opening a PR:

```sh
./gradlew testDebugUnitTest assembleRelease
```

By contributing, you agree your contribution is licensed under the [Apache License 2.0](LICENSE).
