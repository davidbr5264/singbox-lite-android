# sing-box Lite (Android)

Minimalist, lightweight Android VPN client powered by `sing-box` (`libbox`) and your `install.ps1` share-link configuration generator.

## Quick Cloud Build (Zero Local Setup)
1. Create a new GitHub repository and push all files from this archive to the `main` branch.
2. Open the **Actions** tab on GitHub and wait for the **Build sing-box Lite APK** workflow to finish (~5 minutes).
3. Download the **`singbox-lite-debug`** artifact (`app-debug.apk`) and install it on your Android device (supports both `armeabi-v7a` and `arm64-v8a`).

## Supported Share Links
- `vless://` (Reality, TLS, WS, gRPC, HTTPUpgrade, uTLS fingerprints)
- `hy2://` / `hysteria2://` (with `salamander` obfs)
- `tuic://` (v5 UUID:password + congestion control)
- `trojan://` (TLS, WS, gRPC)
- `ss://` (SIP002 Base64 & plain `method:password`)
- Multi-line link lists & Base64 subscription payloads (auto-creates a `urltest` `auto` group when multiple nodes are imported).
