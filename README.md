# Repower VPN

**Android VPN client with a WebView interface, Xray-based connections, Serverless Anti-DPI, Argo/WireGuard protocols, and direct Cloudflare WARP integration.**

This repository contains the **Repower VPN 1.5.0** Android source, build helpers, and release documentation. Version 1.5.0 introduces a complete redesign, core-engine in-app updates, and universal compatibility across all Android devices. The Android project is apktool-based; some Android bridge classes are supplied as prebuilt DEX files.

**Privacy note:** Backups are password-encrypted. See the [permissions and local data guide](docs/PRIVACY.md) for details on local data handling.

[![Latest release](https://img.shields.io/github/v/release/RepowerVPN/RepowerVPN?label=release)](https://github.com/RepowerVPN/RepowerVPN/releases/#release-v1.5.0)
[![GitHub stars](https://img.shields.io/github/stars/RepowerVPN/RepowerVPN?style=social)](https://github.com/RepowerVPN/RepowerVPN)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84?logo=android&logoColor=white)](#download)
[![Languages](https://img.shields.io/badge/languages-FA%20%7C%20EN%20%7C%20RU-blue)](#features)
[![Telegram channel](https://img.shields.io/badge/Telegram-Join%20channel-26A5E4?logo=telegram&logoColor=white)](https://t.me/repowervpn)

<p align="center">
  <img src="docs/images/app-preview.png" alt="Repower VPN app preview; the example server address is obscured" width="360">
</p>
<p align="center"><em>App preview — illustrative image; the displayed server address has been obscured.</em></p>

**Guides:** [Install](docs/INSTALLATION.md) · [Privacy and permissions](docs/PRIVACY.md) · [Roadmap](docs/ROADMAP.md) · [Licensing](docs/LICENSING.md)

## What's New in v1.5.0 — Redesign & Stable

- **Serverless Anti-DPI:** You are no longer forced to use "national" browsers during periods of restricted internet access (the "national internet").
- **Support for Argo and WireGuard:** You can now import your own private servers using these protocols.
- **Fixes for Firefox and Redesign of Fenix and Psiphon:** Improved performance and updated visual design for these components.
- **Robust IPv6 Support:** Enhanced connectivity and compatibility with IPv6 networks.
- **Upgraded In-App Updates:** The update system has been shifted from theme-based updates to core-engine updates.
- **Messenger Reinforcement and Redesign:** Increased stability combined with a fresh new look.
- **Improved Free Subscriptions and Configurations:** Background testing and verification to identify functional configurations *(please note that retrieving working configurations from a subscription may take slightly longer)*.
- **Addition of Cloudflare WARP:** Direct access to the WARP feature within the app.
- **New Icon Animations:** Added fresh motion effects for app icons.

## Features

- VLESS, VMess, Trojan, Shadowsocks, Argo, WireGuard, SOCKS, and HTTP configurations
- Serverless Anti-DPI bypass and direct Cloudflare WARP access
- Subscription import, background verification, and management
- Connection monitoring and automatic failover
- Full IPv4/IPv6 VPN routes, encrypted DNS-over-HTTPS, and tunnel continuity while switching servers
- Encrypted configuration backups, QR import/export, and Android share-sheet import
- Reconnect after network recovery or app resume, privacy controls, and redacted log export
- English, Persian, and Russian interface with redesigned UI and animated icons
- Quick Settings connection tile and an actionable VPN notification
- Core-engine GitHub in-app updater that downloads verified updates; Android confirms installation
- Launcher-app visibility for per-app routing without `QUERY_ALL_PACKAGES`
- Native libraries for ARM64, ARMv7, x86, and x86_64 (installs on all Android devices)

## Download

See the **[Repower VPN 1.5.0 — Redesign & Stable](https://github.com/RepowerVPN/RepowerVPN/releases/#release-v1.5.0)** release (`commit 73e6fd0`):

- [`Repower-1.5.0-universal.apk`](https://github.com/RepowerVPN/RepowerVPN/releases/download/v1.5.0/Repower-1.5.0-universal.apk) — Universal signed Android package *(installs on all Android devices)*

### APK Integrity

```text
Repower-1.5.0-universal.apk SHA-256: 9704E75753F50DD524213C5DF4BF3BB56D29FA3415E1C808812F70A576A9FB6B
