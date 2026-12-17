# Comic Manager

<img src="screenshots/icon.png" width="96" alt="Comic Manager app icon">

Comic Manager is an offline Android comic library and reader for Android 11 or newer. The app uses Android’s document picker and has no internet permission.

## Emulator screenshots

The screenshots feature **Common Orbit**, a fictional collection illustrated for the demo.

<p>
  <img src="screenshots/v1.6.0/grid.png" width="260" alt="Grid layout">
  <img src="screenshots/v1.6.0/cover-flow.png" width="260" alt="Cover Flow layout">
  <img src="screenshots/v1.6.0/reader-vertical.png" width="260" alt="Vertical reader">
</p>

**Library layouts** · [Grid](screenshots/v1.6.0/grid.png) · [List](screenshots/v1.6.0/list.png) · [Cover Flow](screenshots/v1.6.0/cover-flow.png) · [Compact Grid](screenshots/v1.6.0/compact-grid.png) · [Large Grid](screenshots/v1.6.0/large-grid.png) · [Details](screenshots/v1.6.0/details.png)

**Appearance** · [Follow device](screenshots/v1.6.0/settings-system.png) · [Light](screenshots/v1.6.0/settings-light.png) · [Dark](screenshots/v1.6.0/settings-dark.png) · [AMOLED](screenshots/v1.6.0/settings-amoled.png) · [Dark grid](screenshots/v1.6.0/compact-dark.png) · [AMOLED grid](screenshots/v1.6.0/compact-amoled.png)

**More screens** · [Right-to-left reader](screenshots/v1.6.0/reader-rtl.png) · [Search](screenshots/v1.6.0/search.png) · [View drawer](screenshots/v1.6.0/view-options.png) · [Libraries](screenshots/v1.6.0/libraries.png) · [Landscape](screenshots/v1.6.0/landscape.png)

## Open a library

Choose **Create your first library** to name a shelf and confirm its storage folder. Choose **Add an existing library** to index a folder as soon as Android grants access. Both options can use a pasted Android path such as `/sdcard/Documents/Comics` or a document-provider folder URI. Android may require you to confirm a pasted folder in the picker.

The library scans subfolders for comics. It groups loose images in each folder as one comic. Swipe the carousel to browse and tap a cover to open it. Swipe up anywhere on the shelf outside the library pill to reach the comic files. The list and carousel share the saved order. Scroll vertically in the reader, pinch to zoom, or double-tap to toggle zoom. Tap once to reveal reader controls. Settings offers Light, Dark, AMOLED, and Follow device. The reader settings control the page indicator, screen wake, resume position, and double-tap zoom. Changes apply immediately.

Tap the library pill to pick a shelf or add another. With multiple libraries, swipe up on the pill for the next shelf or down for the previous one. Press and hold the library pill to open **Manage library**, where you can rename the library, add individual files, hide or restore comics, rescan, change the storage folder, or delete the library. The app opens source files with read-only access.

## Reading and library tools

- **Continue reading** shows recently opened comics and their progress on the shelf. Tap an entry to resume at the saved page.
- Open the three-dot drawer to choose a layout and sort order. Press and hold a comic to lift it, then drag it to a new position. The surrounding comics move as you drag, and dropping saves the order.
- Tap a white heart to favorite a comic. Tap the red heart to remove it from favorites. **Search** looks across libraries and filters by Unread, In progress, Finished, or Favorites.
- Tap the reader once to reveal **Pages** and **Reader options**. Pages shows thumbnails and jumps to a page. Reader options includes bookmarks, marking a comic finished, and choosing vertical scrolling or right-to-left pages. Swipe right to advance in right-to-left mode. Settings controls the default.
- Open **Manage → Series** to group volumes. The series follows your custom library order, and the last page offers **Next volume**.
- **Backup and restore** in Settings exports an offline JSON file containing library organization, series, favorites, bookmarks, per-comic reading modes, and progress. You can restore on the welcome screen. After restoring on another device, reconnect each folder through **Manage → Change storage folder**. Keep the same folder layout inside each library so Android storage paths can be remapped. Select externally added files again if Android no longer grants access.

## App lock

Open **Settings → App lock** to choose a PIN or password. Comic Manager asks for it on launch and when you return from the background. After setting it up, you can enable fingerprint unlock through Android’s biometric prompt when the device has a supported biometric enrolled. The app credential remains available as a fallback. App lock protects access to the app screen. Your comic files remain in Android storage.

Press and hold a comic title to edit its display name in the app.

## Formats

- CBZ, ZIP, CBR, RAR (including RAR5), CB7, 7z, CBT, TAR, TAR.GZ, and TAR.XZ
- PDF
- Image-based EPUB with image pages referenced from the EPUB spine
- JPEG, PNG, GIF, TIFF, BMP, WebP, and compatible AVIF and HEIF files, including folders of images

GIF pages display a still image. Password-protected documents, split archives, and EPUB text layout are outside the current reader. The app uses local temporary storage for archive extraction.

## Build

Open this directory in Android Studio with JDK 17 or newer, Android SDK 36, NDK 28.2.13676358, and CMake 3.22.1. Run `gradlew.bat assembleDebug lintDebug` on Windows or `./gradlew assembleDebug lintDebug` on macOS or Linux. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Source archives for the native libraries are bundled in `third_party`.


## License

Comic Manager is licensed under the [MIT License](LICENSE). Bundled native libraries retain their own licenses, available in [the app’s license notices](app/src/main/assets/licenses).
