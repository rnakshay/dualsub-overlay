# DualSub Overlay

<img src="docs/banner.png" width="320" alt="DualSub">

**Live translated subtitles on top of any Android TV app.** It reads the
subtitle off the screen, translates it, and shows the translation just above
the original — German → English, or English → German.

![A Prime Video subtitle with its English translation above it](docs/prime-one-line.png)

![An English two-line subtitle with its German translation above it](docs/en-to-de.png)

<sub>Captured on the TV: Prime Video above, an English test still in VLC below.
Prime's video is protected and captures black; on the screen the picture is
behind the text.</sub>

## Features

- **Works with any app** — Prime Video, ARD, Hotstar, YouTube. No integration,
  no plugin: if a subtitle is on screen, it gets translated.
- **Both directions, detected per line** — German gets English, English gets
  German. Or fix the direction on the app's screen.
- **Reads real-world subtitles** — two-speaker dialogue (`- … / - …`), sound
  descriptions (`[sie lacht]` → `[she laughs]`), and the coloured,
  teletext-style subtitles German broadcasters use.
- **About a second behind** the original, on a budget 32-bit TV chip.
- **Light on the TV** — idles between lines, backs off on menus, ~65 MB of RAM.
- **Tells you what it's doing** — a faint corner dot (green / red on error) and
  an event log on the app's screen; `~` marks a line it couldn't read.
- **Private by design** — OCR runs on the TV; only the subtitle text goes to the
  translator.

## How it works

```
 screen ──► change check ──► OCR ──► language ──► Azure ──► overlay
 capture    (200 ms, cheap)  (Tesseract,  (DE or EN)          (above the
                              on device)                       subtitle)
```

| Problem | Solution |
| --- | --- |
| No app exposes its subtitle text to other apps | Capture the screen and OCR the subtitle band. Protected video captures black, which leaves clean text on black — ideal for OCR. |
| Google's ML Kit OCR crashes (`SIGILL`) on the TV's 32-bit kernel | Tesseract, with German and English models; English loads only when needed. |
| OCR too slow on a 4-core 1.3 GHz chip | Read only the text's bounding box, one line per engine in parallel; 2 engines × 2 threads halved OCR time (4 threads each was fighting over the cores). |
| The overlay would read its own translation back in | Subtitles use pure colours (each channel fully on or off); the overlay's yellow has blue at half, so it never counts as text. |
| Menus and home screens burned CPU | Only centred text counts as a subtitle; after repeated misses it checks once a second until the subtitle area is clear. |
| Fading subtitles and player controls produce junk | Confidence threshold, a second read must agree for borderline lines, and a letters-vs-symbols check. |
| Some ARD uploads are sped up, subtitles drift | Handled in the sibling Kodi addon, `mediathek-dualsub`. |

## Performance

Measured live on Prime Video on a TCL Android 11 TV (Realtek, 4× Cortex-A55 @
1.3 GHz, 32-bit, 2 GB RAM):

| | |
| --- | --- |
| Translation shown after a one-line subtitle | ~1.0 s |
| … after a two-line subtitle | ~1.5 s |
| OCR per subtitle (median) | ~0.5 s |
| Memory | ~65 MB (+10 MB once English OCR loads) |
| CPU while subtitles change | under one core on average, up to three for ~0.5 s per new line |
| CPU on menus | a cheap check once a second |

## Use

Open **DualSub Overlay**, press **Turn on** — it returns to whatever was
playing. Open it again to turn it off, change direction (*Auto-detect*,
*German → English*, *English → German*), switch **Start after reboot** on so
it comes back by itself when the TV restarts (on TCL TVs, also set its
auto-start to *Open* in Safety Guard → Permission Shield, or the firmware
never tells it the TV booted), or see what it has been doing —
newest first; press → on the remote to scroll back through it:

<table>
<tr>
<td valign="top"><img src="docs/controls.png" width="240" alt="The app's buttons: Turn off, the subtitle direction, Start after reboot"></td>
<td valign="top"><img src="docs/event-log.png" width="560" alt="The event list on the app's screen"></td>
</tr>
</table>

While it runs, a faint dot sits in the top-left corner — green while working,
red after an error until the next line translates:

![The corner indicator](docs/badge.png)

## Setup

You need an Android TV with **adb** enabled (Settings → Device preferences →
About → press *Build* 7 times, then Developer options → USB / network
debugging), and a computer with the Android SDK.

**1. Build and install**

```
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**2. Grant the two permissions** — screen capture without a prompt, and drawing
over other apps:

```
adb shell appops set de.dualsub.overlay PROJECT_MEDIA allow
adb shell appops set de.dualsub.overlay SYSTEM_ALERT_WINDOW allow
```

**3. Add a translator key.** Azure Translator is the default: its free tier
(F0) gives 2,000,000 characters a month — about forty hours of TV — and stops
at the cap rather than billing. In the [Azure portal](https://portal.azure.com/#create/Microsoft.CognitiveServicesTextTranslation)
create a Translator resource on the **Free F0** tier, then copy **KEY 1** and
the **Location/Region** from its *Keys and Endpoint* page:

```
./set-key.sh --azure  # paste the key (nothing is echoed), then type the region
```

DeepL reads better but its free plan is 500,000 characters a month. To use it
instead, skip the Azure key (or remove it with `./set-key.sh --azure --remove`)
and store a [DeepL API](https://www.deepl.com/pro-api) key; free keys end in
`:fx`:

```
./set-key.sh          # paste the key at the prompt; nothing is echoed
```

The script pipes the key over adb straight into the app's private storage — it
is never written to a file or passed as a command-line argument. `--show`
prints what the TV has, masked; `--file` and `--stdin` read the key from a file
or a password manager. With the TV on the network instead of USB, prefix it
with `TV_ADDR=192.168.0.50:5555`.

**4. Turn it on** from the **DualSub Overlay** app on the TV.

<details>
<summary>adb commands, logs and the OCR benchmark</summary>

```
adb shell am start -n de.dualsub.overlay/.StartActivity --es action start
adb shell am start -n de.dualsub.overlay/.StartActivity --es action stop
adb logcat -s DualSubOcr          # every line, with its timings
```

The benchmark runs the live OCR on saved screenshots in `files/bench/*.png`, so
settings can be compared on identical input:

```
adb shell am start -n de.dualsub.overlay/.StartActivity \
    --es action bench --ei omp 2 --ei engines 2
adb logcat -s DualSubOcr | grep BENCH
```

`omp` is OpenMP threads per engine. One engine (`--ei engines 1`) saves ~15 MB
and peak CPU but leaves two-line subtitles ~2 s behind.

</details>

## Next steps

- **Any language pair** — Tesseract has ~100 languages and DeepL ~30; download
  the two OCR models a user picks, and let the translator detect each line's
  language.
- **No API key** — Google ML Kit's on-device translation is free and offline
  (~59 languages). Its OCR crashes on this TV, so the translator needs testing
  on 32-bit devices first; DeepL would stay as the higher-quality option.
- **Phone and tablet version** — the same pipeline, where the overlay
  permission is a normal settings toggle; a far larger audience than TV.
- **Play Store** — needs the overlay permission to be grantable without adb
  (many TV builds hide it), a privacy policy, and the current target SDK.
- **Learning mode** — keep the lines you've seen with their translations and
  export them as flashcards (e.g. Anki).

## Credits and licence

OCR models `deu` and `eng` from
[tesseract-ocr/tessdata_fast](https://github.com/tesseract-ocr/tessdata_fast)
(Apache 2.0). OCR via
[Tesseract4Android](https://github.com/adaptech-cz/Tesseract4Android).

The code is MIT licensed (`LICENSE`); bundled third-party parts keep their own
licences, listed in `THIRD_PARTY_NOTICES.md`.
