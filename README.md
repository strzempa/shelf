# Shelf

A clean, tvOS-style home screen for Amazon Fire TV, with no ads and no sponsored rows.

![Shelf on a Fire TV Stick 4K](docs/screenshot.jpg)

- A blurred "top shelf" backdrop and 16:9 tiles that lift on focus, with a clock.
- **Press Home and you get Shelf**, not the Amazon home screen.
- Reorder tiles: hold OK, move with the arrows, then press OK.
- Hide apps you never use: Menu → *Hide*. Amazon's system apps are hidden by default.
- **Open an app when the TV turns on**: Menu → *Open when the TV turns on*. This suits a smart
  home dashboard, a TV app or a music app.
- *Settings* and *Fire TV* tiles still take you to the Amazon screens when you need them.
- **Updates** for Shelf and Shelf Mirror from GitHub Releases, offered once a day or from
  Menu → *Check for updates*.
- When Shelf Mirror turns the TV on for AirPlay, Shelf shows that instead of the "TV on" app.
- English and Polish.

> Fire TV is a trademark of Amazon. This project is not affiliated with or endorsed by Amazon.

## How Home works on Fire TV

Fire OS ignores third-party launchers and keeps the Home button for itself. Shelf therefore
includes an **accessibility service** that notices when the Amazon home screen comes up and opens
Shelf instead. It does not read or send anything, and it only looks for window changes.

Fire OS also holds back app launches for ~5 s after Home is pressed. To hide that delay, Shelf
shows a snapshot of itself over the Amazon screen straight away. Remote presses made during
those seconds are queued and replayed, so they are not lost.

This relies on how Fire OS behaves today, and an Amazon update could break it. Tested on a Fire TV
Stick 4K (1st gen, Fire OS 7.7).

## Install

1. On the Fire TV: *Settings → My Fire TV → Developer options → ADB debugging: ON*.
2. Download `Shelf.apk` from [Releases](../../releases), then:
   ```bash
   adb connect <fire-tv-ip>:5555
   adb install -r Shelf.apk
   # turn on the Home button service (Fire OS has no menu for third-party ones)
   adb shell settings put secure enabled_accessibility_services dev.shelf.launcher/dev.shelf.launcher.HomeRedirectService
   adb shell settings put secure accessibility_enabled 1
   # optional, for updates from Shelf
   adb shell appops set dev.shelf.launcher REQUEST_INSTALL_PACKAGES allow
   ```
3. Press Home.

To uninstall, run `adb uninstall dev.shelf.launcher`, and Home goes back to the Amazon screen.

## Build

You need the Android SDK (build-tools and a platform) and a JDK 17+. Gradle is not needed.

```bash
export ANDROID_HOME=~/Library/Android/sdk     # or wherever your SDK is
./build.sh                                    # -> build/Shelf.apk
```

Without a key, the first build creates a throw-away signing key in `local.keystore`. To sign with
your own key, set `KEYSTORE`, `KEYSTORE_PASS` and `KEY_ALIAS` (in the environment or a
`local.env` file). `VERSION_NAME=1.2.0 ./build.sh` sets the version. CI does this from the tag
(`v1.2.0`).

## See also

[Shelf Mirror](https://github.com/strzempa/shelf-mirror) is a free AirPlay screen-mirroring and audio receiver for Fire
TV. If it is installed, Shelf starts it as soon as the Fire TV boots.

## Support

Shelf is free and has no ads. If it made your Fire TV nicer to use, you can buy me a coffee:

[![Buy me a coffee on Ko-fi](https://img.shields.io/badge/Ko--fi-Buy%20me%20a%20coffee-FF5E5B?logo=ko-fi&logoColor=white)](https://ko-fi.com/strzempa)
[![Sponsor on GitHub](https://img.shields.io/badge/GitHub%20Sponsors-%E2%9D%A4-db61a2?logo=githubsponsors&logoColor=white)](https://github.com/sponsors/strzempa)

## License

MIT, see [LICENSE](LICENSE).
