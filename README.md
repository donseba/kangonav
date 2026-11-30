# kanGOnav

A launcher for Android car head units, built on a Renault Kangoo with an HCN unit (MediaTek MT8163,
Android 9, 2 GB RAM): a home screen with radio, music, phone and a big map panel.

## Free, or with a licence

- **Free:** the map panel holds a map app of your choice (Organic Maps, OsmAnd, Google Maps, …). On
  units where the launcher has system rights the app runs inside the panel; otherwise a tap on the
  panel opens it.
- **With a licence:** the built-in map with navigation that also works without a connection: a
  [MapLibre](https://maplibre.org) map, routes calculated on the unit by
  [Valhalla](https://github.com/valhalla/valhalla), turn-by-turn guidance by
  [Ferrostar](https://github.com/stadiamaps/ferrostar) (turn arrows, lanes, voice, speed limits,
  rerouting), offline search, and areas (map + routes + search) to download. The licence also
  unlocks three themes besides the standard one: Outrun, Catppuccin and Gruvbox, each light and
  dark, each with its own map colours. Licences are available
  at [savage-software.com](https://savage-software.com); enter the code in
  **Settings → Navigation → Map → Licence**. An expired licence keeps what is on the unit working;
  new downloads and the route server need a valid one.

The map data is © OpenStreetMap contributors (ODbL); the licence pays for the service, never for
the data.

## Download

Every [release](https://github.com/donseba/kangonav/releases) has two APKs, built by GitHub
Actions from the tagged code ([build.yml](.github/workflows/build.yml)):

- `kangonav-<version>-standard.apk` runs on any unit with Android 8 or newer.
- `kangonav-<version>-system.apk` is for units whose firmware is signed with Android's public test
  key; there it gets system rights.

`SHA256SUMS` lists their checksums. Both are signed with that public test key, so anyone can sign
an APK the same way: install kanGOnav only from this page.

## Building

```bash
./gradlew :app:assembleKangonavStandardRelease   # any unit
./gradlew :app:assembleKangonavSystemRelease     # units whose firmware is signed with the AOSP test key
```

Needs the Android SDK (`local.properties` with `sdk.dir`) and Android 8 or newer on the unit. The
system variant gets system rights on firmware signed with Android's public test key
(`keys/aosp-test`): the map app inside the panel, the native radio, and switching off the maker's
apps without root.

## Licence

[PolyForm Noncommercial 1.0.0](LICENSE): you may read, build, change and use the code for
noncommercial purposes. Selling it or using it commercially is not allowed. Third-party parts keep
their own licences: [THIRD_PARTY.md](THIRD_PARTY.md).
