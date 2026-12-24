# Base of this modification

This file is written by `scripts/write-upstream.sh` and checked in CI.

- Project: https://github.com/EwenLoy/ByeByeDPI-x-tg
- Release: https://github.com/EwenLoy/ByeByeDPI-x-tg/releases/tag/v2.0.10
- Tag: `v2.0.10`
- Commit: `72a3f2e074e37c751e93f3a778308b4e7564006e`
- Date: 2026-11-26

EwenLoy's project is itself based on https://github.com/romanvht/ByeByeDPI. Changes are taken from EwenLoy only.

## Submodules

| Path | Commit |
|---|---|
| `app/src/main/cpp/byedpi` | `ba532298de7b28cfe854aea83d061369d13ca290` |
| `app/src/main/jni/hev-socks5-tunnel` | `4d6c334dbfb68a79d1970c2744e62d09f71df12f` |
| `app/src/main/jni/hev-socks5-tunnel/src/core` | `4be2e621813ba0315cfacd995bf501bde91d6996` |
| `app/src/main/jni/hev-socks5-tunnel/third-part/hev-task-system` | `8d83bbbf79557138726c8ee5a5fae99cbb978d61` |
| `app/src/main/jni/hev-socks5-tunnel/third-part/lwip` | `07dbf162c718cc78ddedb9e67c6ebd17065eaf13` |
| `app/src/main/jni/hev-socks5-tunnel/third-part/yaml` | `efa36117a8646d26d12b58e05bac472d7854a70d` |

## Prebuilt library

The Telegram engine comes from the base project as a binary. Its Rust sources are in `third-party/tg-ws-proxy-rs`.

| File | SHA-256 |
|---|---|
| `app/src/main/tglibs/arm64-v8a/libtgwsproxy.so` | `618954ee23497ca9caff671270ffa8b0f948e936c232e71e27672fb1d81c57bd` |
| `app/src/main/tglibs/armeabi-v7a/libtgwsproxy.so` | `f285bccaee81d65ae7553a923f6eb14579c0f048cea55cfbe81a83f858fb6d7e` |

## Tools

JDK 17, Gradle 8.14.3, Android Gradle Plugin 8.11.0, Kotlin 2.2.0, compileSdk 36, CMake 3.22.1, NDK: default of the Android Gradle Plugin.
Rust is not needed for the app. The library is built separately, see `third-party/tg-ws-proxy-rs`.

## Integrated releases

| Tag | Commit | Date |
|---|---|---|
| `v2.0.10` | `72a3f2e074e37c751e93f3a778308b4e7564006e` | 2026-11-26 |
