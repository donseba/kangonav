# Third-party software and data

kanGOnav's own code is under the PolyForm Noncommercial License 1.0.0 (see LICENSE). It builds on:

| Part | Used for | Licence |
|---|---|---|
| [MapLibre Native](https://github.com/maplibre/maplibre-native) | drawing the map | BSD-2-Clause |
| [Valhalla](https://github.com/valhalla/valhalla) / [valhalla-mobile](https://github.com/Rallista/valhalla-mobile) | routes on the unit | MIT |
| [Ferrostar](https://github.com/stadiamaps/ferrostar) (core) | turn-by-turn guidance | BSD-3-Clause |
| [JNA](https://github.com/java-native-access/jna) | Ferrostar's bridge to its core | Apache-2.0 / LGPL-2.1 |
| [Protomaps basemaps](https://github.com/protomaps/basemaps) | the map style (adapted for the car; not "Protomaps") | BSD-3-Clause, design CC0 |
| Noto Sans (in `app/src/main/assets/maplibre/fonts`) | map labels | SIL Open Font License 1.1 (`OFL.txt`) |
| Map icons (Protomaps basemaps-assets) | map symbols | MIT |
| [PMTiles](https://github.com/protomaps/PMTiles) | the map file format | BSD-3-Clause |
| [Catppuccin](https://github.com/catppuccin/catppuccin) and [Gruvbox](https://github.com/morhetz/gruvbox) palettes | the Catppuccin and Gruvbox themes (screens and map) | MIT |
| AndroidX, Kotlin | the app | Apache-2.0 |

**Map data:** © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors, available under
the [Open Database License (ODbL)](https://opendatacommons.org/licenses/odbl/). The maps, route
packages and search index that kanGOnav downloads are made from it; the licence pays for the
service (downloads, route server, the built-in navigation), never for the data.

`keys/aosp-test` holds Android's **public** AOSP test keys (from the Android source), so the system
flavor can be installed on head units whose firmware is signed with them. They are not secret.
