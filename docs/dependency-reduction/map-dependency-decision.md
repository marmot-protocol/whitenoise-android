# Map dependency: MapLibre picker with capped online tiles

Status: accepted. Tracks [#3258](https://github.com/marmot-protocol/whitenoise-android/issues/3258)
under the [post-release tracker](https://github.com/marmot-protocol/whitenoise-android/issues/3241).

## Decision

The location picker renders with MapLibre Native Android
(`org.maplibre.gl:android-sdk-opengl`, BSD-2-Clause) and replaces
osmdroid 6.1.20, whose upstream repository is archived and receives no updates.
The map loads vector tiles online from OpenFreeMap. The app ships no basemap,
downloads no offline region and keeps no tile cache on disk.

An external map app does not replace the picker: the documented Android map
intent displays a location but returns no selected coordinate. Received
locations keep their local card and open the Maps link only when tapped.

## What the tile server can learn

| Control | Where | Effect |
| --- | --- | --- |
| Zoom cap | `PICKER_MAX_TILE_ZOOM` in [PickerMapStyle.kt](../../app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/share/PickerMapStyle.kt), set as the style source's `maxzoom` and enforced by `PickerMapRequestPolicy` in [PickerMapNetwork.kt](../../app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/share/PickerMapNetwork.kt) | No tile above zoom 14 is requested, whatever the TileJSON declares. A zoom-14 tile spans about 2.4 km at the equator and 1.5 km at 50° latitude; the renderer overzooms it for street views. |
| Endpoint allowlist | `isAllowedPickerMapRequest` | Only HTTPS on port 443 to `tiles.openfreemap.org` leaves the app, with no query or fragment that could carry finer tile coordinates. Any other request gets a local 403. |
| Fixed style | `pickerMapStyleJson` | The style is built in the app: one vector source and one font source, no sprite, raster or remote style URL. |
| Request headers | `PickerMapRequestPolicy` | A generic `MapLibre` User-Agent, no Referer and no Cookie. |
| No redirects | `pickerMapHttpClient` in PickerMapNetwork.kt | A redirect fails instead of reaching a URL the policy never checked. |
| No disk cache | `PickerMapRuntime` | The OkHttp cache is disabled and MapLibre's ambient cache is set to zero bytes. The map loads no data until MapLibre confirms that limit. Tiles live only in renderer memory. |
| Received cards | [LocationBubble.kt](../../app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/share/LocationBubble.kt) | Receiving or displaying a location makes no map request. |

The server still sees the device's IP address and which zoom-14 tiles are on
screen, but not the picked point. One tile spans roughly 1.5–2.5 km. The
picker opens at camera zoom 16, so a view inside one tile reveals only that
tile, while a view across a tile edge fetches two or four tiles and narrows the
viewed area to about one screen (roughly 0.5–1 km). OpenFreeMap states that it keeps no IP logs and is served through
Cloudflare. Hiding the IP needs a proxy the project operates; a lower cap
reduces street detail. Either is a separate decision.

## Verification

- [PickerMapPrivacyTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/share/PickerMapPrivacyTest.kt)
  covers the allowlist, the zoom cap, local blocking, header stripping and the
  style's endpoint set.
- [LocationLookupOwnershipCoverageTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/share/LocationLookupOwnershipCoverageTest.kt)
  keeps manual pans and explicit locates under `LocationLookupOwner`; only user
  gestures count as a pan.
- [PickerMapLifecycleTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/share/PickerMapLifecycleTest.kt)
  checks that the map view follows attach, host stop, resume and detach.
- [LocationPickerDeviceTest](../../app/src/androidTest/java/dev/ipf/whitenoise/android/ui/conversation/share/LocationPickerDeviceTest.kt)
  runs the production picker offline on a device: a failed lookup sends nothing,
  closing cancels a pending lookup, and the located point survives a host stop
  and is the one sent.
- [MED-012](../manual-release-testing/cases/MED-012.md) covers rendering,
  themes, attribution and the offline picker on a device.

The OpenGL ES artifact runs on every supported device. The default
`android-sdk` artifact uses Vulkan and declares Vulkan 1.0 as a required
feature, which would hide the app from devices without it. MapLibre also
declares `ACCESS_WIFI_STATE`, which its code never reads; the app manifest
removes it.

MapLibre adds a native renderer for each shipped ABI. In the 13.8.0 OpenGL AAR,
`libmaplibre.so` is 11.1 MB uncompressed for arm64-v8a and 8.1 MB for
armeabi-v7a; the 64-bit libraries use 16 KiB load alignment. The staging APK
size report shows the packaged delta.
