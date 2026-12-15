# sing-box Lite (Android)

Minimalist, lightweight Android VPN client powered by `sing-box` (`libbox`), featuring per-app proxy routing, a Quick Settings status bar tile, AES-256-GCM Keystore credential encryption, and separate `armeabi-v7a` / `arm64-v8a` split APKs.

## Quick Cloud Build (Zero Local Setup)
1. Push all files from this archive to the `main` branch of your GitHub repository.
2. Open the **Actions** tab on GitHub and wait for **Build sing-box Lite APK** to complete.
3. Download the APK artifact matching your device CPU architecture:
   - **`singbox-lite-armeabi-v7a`** (`app-armeabi-v7a-release.apk`) for 32-bit ARM devices
   - **`singbox-lite-arm64-v8a`** (`app-arm64-v8a-release.apk`) for 64-bit ARM devices

## Features
- **Proxy Bypass Domains:** Listed domains (and their subdomains) connect directly and resolve through the local network's DNS. Matching uses the TLS SNI / HTTP Host / QUIC server name.
- **Per-App Proxy Routing:** Route all apps, proxy only selected apps (Include mode), or bypass selected apps (Exclude mode) via Android `VpnService`.
- **LAN Sharing:** Optional HTTP + SOCKS5 proxy (default port 2080, password protected) for other devices on the same Wi-Fi, hotspot or USB tether. Set it as their proxy; apps that ignore proxy settings are not covered. SOCKS5 UDP may not work while the VPN is up.
- **Quick Settings Status Bar Tile:** Add **sing-box VPN** next to Wi-Fi, Bluetooth, and Airplane mode to toggle the tunnel from anywhere.
- **Share Link & Subscription Parser:** Supports `vless://`, `hy2://`, `tuic://`, `trojan://`, `ss://`, `anytls://`, and Base64 subscription payloads.
