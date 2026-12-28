# Security Policy

## Supported versions

Only the latest published release and the `main` branch receive security fixes.

## Reporting a vulnerability

Please **do not** open a public issue for a vulnerability that could expose user data,
grant unauthorized call control, or bypass the update verification.

- Email: **support@7319520.xyz**

Please include:

- affected version / commit;
- steps to reproduce on a non-rooted device when possible;
- impact (privacy, local privilege, call control, update channel, etc.);
- optional proof of concept, with all personal data removed.

We will acknowledge receipt and work on a fix before any public disclosure.

## Security design

- Local-first processing; the app has no account, analytics, ads, or crash-tracking SDK.
- `android:allowBackup="false"`; calibration, preferences, and short-lived diagnostics stay in app-private storage.
- Permissions are minimal and optional features can be denied independently.
- Network access is limited to:
  - update metadata and APK downloads from this repository's GitHub Releases or its Cloudflare Worker proxy;
  - the public `announcements.json` file.
- Update links are checked against the repository's GitHub / Cloudflare host allowlist, the APK is SHA-256 verified, and installation is always confirmed by the user through the Android system installer.
- The Cloudflare Worker is a read-only, stateless proxy with a fixed upstream repository; it is not an open proxy and needs no GitHub token.
- Signing secrets are stored only in GitHub Actions Secrets and are never committed.
- Release tags are immutable after publication; branch and tag protection are enabled.

## Out of scope

- Attacks that require a rooted device or an unlocked bootloader with full system control.
- Vulnerabilities in third-party apps (WeChat, carrier dialer, Telegram, etc.) whose notifications are displayed.
- Vulnerabilities in Shizuku or the Android system itself.
