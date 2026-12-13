# Kitcord

Android-first Discord client project built on the Rust core of [Serein](https://github.com/ViceVerse-cz/Serein).

The upstream desktop application and egui UI have been removed. Kitcord will use a new Android interface built with Kotlin and Jetpack Compose, with Rust providing reusable protocol, networking, data and voice components.

## Upstream and licensing

The Rust core is derived from Serein. Upstream notices and license files are retained in this repository. See `LICENSE-MIT`, `LICENSE-APACHE` and `THIRD_PARTY_NOTICES.md`.

## Current status

This is the source migration stage. Android UI, Android-native media capture, and the Kotlin/Rust bridge are not implemented yet.

## Important compatibility notice

Serein documents that automating normal Discord user accounts outside Discord's official OAuth2/bot API violates Discord's Terms of Service and can lead to account termination. Technical interoperability does not imply platform approval.
