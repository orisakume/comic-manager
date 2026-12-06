# Comic Manager

Comic Manager is an offline Android comic library and reader for Android 11 or newer. The app uses Android’s document picker and has no internet permission.

## Emulator screenshots

The shelves below contain fictional comics made for the screenshots.

<p>
  <img src="screenshots/library.png" width="260" alt="Comic library and cover carousel">
  <img src="screenshots/comic-files.png" width="260" alt="Comic file list with cover thumbnails">
  <img src="screenshots/reader.png" width="260" alt="Fullscreen comic reader">
</p>

<img src="screenshots/landscape.png" width="780" alt="Landscape carousel with reader controls">

[First-run setup](screenshots/onboarding.png) · [Settings](screenshots/settings.png)

## Open a library

Choose **Create your first library** to name a shelf and confirm its storage folder. Choose **Add an existing library** to index a folder as soon as Android grants access. Both options can use a pasted Android path such as `/sdcard/Documents/Comics` or a document-provider folder URI. Android may require you to confirm a pasted folder in the picker.

The library scans subfolders for comics. It groups loose images in each folder as one comic. Swipe the carousel to browse and tap a cover to open it. Swipe up anywhere on the shelf outside the library pill to reach the comic files. In that list, choose **Reorder** and use the arrows to move titles. The list and carousel share the saved order. Scroll vertically in the reader, pinch to zoom, or double-tap to toggle zoom. Tap once to reveal reader controls. Settings offers Light, Dark, AMOLED, and Follow device. The reader settings control the page indicator, screen wake, resume position, and double-tap zoom. Changes apply immediately.

Tap the library pill to pick a shelf or add another. With multiple libraries, swipe up on the pill for the next shelf or down for the previous one. Open **Manage** to rename a library, add individual files, hide or restore comics, rescan, change the storage folder, or delete the library. The app opens source files with read-only access.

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