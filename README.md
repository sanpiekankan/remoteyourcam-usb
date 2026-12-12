    Copyright 2013 Nils Assbeck, Guersel Ayaz and Michael Zoech
    
    Licensed under the Apache License, Version 2.0 (the "License");
    you may not use this file except in compliance with the License.
    You may obtain a copy of the License at
    
        http://www.apache.org/licenses/LICENSE-2.0
    
    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.

## RemoteCam (new Android app)

`app/` is a new app on top of the original PTP protocol layer, now the `camera-core/` module
(`camera-core/src/main/java`; the legacy `res/` is reused for property icons).

Build: `gradle :app:assembleDebug` (JDK 17, AGP 9, `minSdk 28`). `androidCompileSdk` in
`gradle.properties` sets compile/target SDK (35 here; use 36 once that SDK is installed).
Create `local.properties` with `sdk.dir=...` if `ANDROID_HOME` is not set.

Changes: system USB permission with explicit `FLAG_IMMUTABLE` PendingIntent, receivers registered
with export flags, interface claiming, safe permission and detach handling, a bounded
synchronous bulk-transfer loop instead of the old `UsbRequest` pipeline, no ACRA/INTERNET/storage
permissions, adaptive phone/tablet UI, live view and shutter state feedback, JPEG preview export
through the system file picker. The session closes when the app leaves the foreground.

Not yet verified on real hardware: Canon/Nikon sessions, live view, capture and image transfer.

### Appearance

Open **更多** (More) on the shooting screen and select the light or dark theme.
The change takes effect immediately without disconnecting the camera or stopping downloads.
Dark is the default, and the app remembers your choice across launches.

### Photo and video library

The camera media library lists photos and common video files together. JPEG/RAW pairs retain
their existing grouping; each video is a separate item. Tap a video for its camera-provided
cover, then tap Play to cache the complete original over USB and play it inside the app.
Missing camera thumbnails use a video placeholder and never trigger an automatic full transfer.
Playback uses Android's system codecs; unsupported videos can still be downloaded unchanged.

Use the storage-card selector above the grid to browse all cards (the default) or one
camera-reported SD/CF/other card. Labels include the storage ID to distinguish cards with
the same name; empty cards are also selectable. Switching filters the cached/incoming
media immediately, resets selection and scroll position, and only shows live arrivals
from the selected card. Existing queued downloads keep their original files.
This changes the browsing scope, not the camera's capture/write destination.
Choose **Refresh storage cards** in the selector (or refresh the library) after changing
cards. If the selected card disappears, the library reports it and returns to all cards.
The first visit enumerates the camera's cards even if a recent capture is already cached.
If an individual card cannot be read, the library reports it and still loads readable cards.
Live polling shares its read budget across cards and corrects media with an unknown card
once the camera lists it under a specific storage.

Use **Filter / Sort** next to the card selector to show photos or videos, choose one or
more capture dates (including unknown dates), filter photo star ratings, or sort capture
time and ratings in either direction. Dates come from all loaded media in the selected
storage scope, independently of other filters. Unknown dates and ratings sort last.
The filter is a bottom-aligned dialog in portrait and a scrollable dialog in landscape.
Applied filters survive rotation. Selection and preview navigation operate on the filtered items.

Star ratings are read from the same USB thumbnail payload when present, and from the
original metadata when a large preview is already being loaded. For visible photos
without a thumbnail rating, or when filtering/sorting by stars, the app reads the first
128 KiB in the background if the camera advertises PTP `GetPartialObject`. JPEGs
start with a 16 KiB probe and only fetch the remainder if needed. Visible-photo
ratings take priority over queued thumbnail prefetch, but not over an opened preview.
If the original
prefix has no rating but identifies a Canon CR2/CR3 embedded JPEG, the app reads
only that preview's metadata prefix (at most one additional read of 128 KiB).
Bytes already buffered are reused; a full RAW download is never started for ratings.
The app looks for EXIF `Rating`/`RatingPercent` and XMP `Rating`. Unverified proprietary
MakerNote tags and undocumented PTP rating properties are not interpreted. An explicit
zero is unrated; a missing or inaccessible tag is unknown. An explicit rating from the
original or its embedded preview overrides the USB thumbnail rating. A readable JPEG rating takes precedence over its paired
RAW rating. Refreshing rereads ratings when needed. Real-camera and format coverage has
not yet been verified; compare camera-rated originals against ExifTool when qualifying a model.

The navigation bar below the grid shows the visible item range and provides one-tap jumps
to the top or bottom of the currently loaded list, without scrolling through intermediate
thumbnails. Unavailable directions are disabled, including when the list is empty or fits
on one screen. Returning to the top also clears the new-photo badge.

Single and mixed batch downloads use bounded-memory PTP streaming into the selected document
folder. A completed video preview cache is reused for downloads. Standard `GetObject` container
length limits apply; unknown lengths and oversized objects are rejected rather than truncated.

Validation: `gradlew :app:assembleDebug :app:testDebugUnitTest :camera-core:testDebugUnitTest`.
Real-camera multi-card discovery, card changes, playback, large transfers and device/codec compatibility still require hardware
validation; see `doc/VideoMedia.md`.

## Remote Your Cam OSS

This Android app allows you to control a Canon or Nikon DSLR camera through USB.
Since we no longer have time developing this app we decided to open source the code.
Maybe someone else wants to base their own app on this.

### Features

* Capture photos
* Review your taken photos
* Display current exposure mode
* Bulb shooting (Canon only)
* Live View
  * Histogram (Canon only)
  * Drive Focus
  * Adjustable duration of the captured picture in Live View mode
  * Zooming and panning in active Live View
* Gallery with fullscreen picture review, zooming and panning
* Picture stream showing captured pictures
* Control of the following properties:
  * White balance
  * Shutter speed
  * Iso sensitivity
  * Aperture priority
  * Color temperature
  * Auto focus metering mode (Nikon only)
  * Setting the focus point (Nikon only)
  * Setting the focus rectangle in live view (Nikon only)
  * Exposure Compensation

