# MultiSound

Multi-speaker audio for Android (Kotlin, Jetpack Compose, Media3).

## Get the APK (no Android Studio needed)

1. Create a new empty repository on github.com (for example `MultiSound`).
2. Upload this project to it. With git installed:

   ```bash
   cd MultiSound
   git init
   git add .
   git commit -m "MultiSound"
   git branch -M main
   git remote add origin https://github.com/<your-username>/MultiSound.git
   git push -u origin main
   ```

3. Open the repository's **Actions** tab. The **Build APK** workflow starts by itself (about 5 to 8 minutes the first time).
4. Open the finished run and download **MultiSound-debug-apk** from the *Artifacts* section. Unzip it to get `app-debug.apk`.
5. Copy the APK to your phone and open it. Android will ask you to allow installs from that source once.

To build again later: Actions > Build APK > *Run workflow*.

## Build locally instead

Open the folder in Android Studio and press **Build > Build APK(s)**, or run `./gradlew assembleDebug`
(output: `app/build/outputs/apk/debug/app-debug.apk`).

## How it works

* **Bluetooth / phone mode** – plays through whatever route Android has (Media3 ExoPlayer). The Bluetooth tab
  scans, pairs, shows connection status and phone capabilities (LE Audio, Auracast). Android itself decides how
  many classic Bluetooth speakers play at once, so connecting happens in system Bluetooth settings.
* **Wi-Fi sync mode** – install the app on other phones/tablets, turn on *Speaker* mode on them, then pick them on the
  *Wi-Fi* tab of the host. The host decodes the song and streams it to every speaker with a shared start time
  (each speaker estimates the host's clock, pre-buffers, and starts exactly on schedule). Per-speaker volume and a
  delay trim are available.

## Known limits

* The host must stay open (screen can dim) while playing in Wi-Fi mode.
* About 1.5 s gap between songs in Wi-Fi mode (each song is re-synchronised).
* Different devices have different audio latency; use the per-speaker *Delay trim* slider to line them up.
* One host per speaker at a time. Stereo and mono files only.
