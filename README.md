# Skylight photo frame replacement app (unofficial)

A small, self-hosted photo-frame app for digital picture frames that run an old Android build, plus a tiny photo server.
It shows a public iCloud shared album full screen, with a soft crossfade, a clock, swipe to go forward/back, and muted-by-default videos.

> **Unofficial. Not affiliated with, endorsed by, or supported by Skylight or Apple.** "Skylight" and "iCloud" are trademarks of their
> owners and are used here only to say which products this works with. This project contains none of their code, apps or logos.
> You use it at your own risk. Changing software on a device can void its warranty and, if you make a mistake, can leave it
> unusable. Back up first (step 1) and read the **Security warning** below before you start.

## What problem is this for?

On at least one frame (tested on exactly one), the built-in app updated itself on **2026-12-15** to a much newer version than the frame's
old Android supports, and from then on the screen kept going black. Nobody has proven the update is the cause; this project is simply a way to stop
depending on that app. If your frame never blanks, you do not need this.

**Tested on (exactly one frame): the Skylight Frame 3 ("Skylight 3").** What the frame itself reports (all read with `adb`, nothing assumed):

| | |
|---|---|
| Model name (per the owner) | Skylight Frame 3 ("Skylight 3"). The device's own properties don't mention that name: it identifies itself generically as a Rockchip `rk312x`. |
| Board / SoC | `ro.board.platform` = `rk312x` (Rockchip RK312x family), `ro.hardware` = `rk30board` |
| Android | 5.1.1 (API 22), build `rk312x-userdebug 5.1.1 LMY49F D106.V0.10 test-keys` (a *userdebug* build: `ro.debuggable=1`, `ro.secure=0`, `adb shell` runs as root) |
| Screen | `wm size` = 1280x800, density 160 dpi (about a 9.4 inch diagonal by that arithmetic; I did not measure it, and it may be sold as a "10 inch" frame) |
| Memory | about 1 GB RAM; roughly 1 GB for apps and data |
| Built-in apps seen | `com.skylight` 6.7.5 as the system app, which updated itself on **2026-12-15** to 26.24.1 (it targets a far newer Android than 5.1.1); plus a helper package `skylight.watchdog` 3.7.0 |
| Connection | micro-USB port; USB ADB worked right away with a data cable |

Frames from the same product line may share this setup, but yours may differ: run the checks below before you change anything.

**Which frames can this work on?** Only frames where you can already talk to the device over **ADB** (Android Debug Bridge). The one this
was built on is a Rockchip device running Android 5.1.1 (a "userdebug" build, where ADB gives a root shell) with a micro-USB port.
If your frame is a different model, or ADB is locked, this will not work, and you should not try to force it (no recovery modes, no button tricks).

**Check for ADB first (read-only, changes nothing):**

1. Install Android platform-tools (`adb`) on your computer. https://developer.android.com/tools/releases/platform-tools
2. Connect the frame to your computer with a *data* micro-USB cable (many cables are charge-only).
3. Run `adb devices`. You should see one device marked `device` (not `unauthorized`, not empty).
4. Run `adb shell getprop ro.build.version.release ro.build.type ro.debuggable` and `adb shell id`. This project was built on: `5.1.1`, `userdebug`, `1`, and `uid=0(root)`.

If step 3 shows nothing, stop here: this guide does not apply to your frame.

## What you need

- The frame, a micro-USB data cable (needed **once**), and a computer on the same home network (Mac or Linux; Windows via WSL).
- `adb`, `java` (any 8+), `curl`, `unzip`, `zip`, and Node.js 18+ (for the photo server). `ffmpeg` is optional but recommended (it makes the soft blurred side bars).
- An iCloud **shared album** with *Public Website* turned on (below), or just a folder of `.jpg` photos.

## How it works

```
iCloud shared album  --->  photo server (this repo's /server, on your computer)  --->  frame app (Wi-Fi)
```

The server downloads the album to a local folder every 15 minutes and serves the **original** photo files, untouched. The frame app downloads each
photo (and a blurred background made with ffmpeg), shows it for 45 seconds, and checks for new photos every minute. The frame never talks to iCloud itself.

## Step 0: set up the photo link (iCloud shared album)

1. In the Photos app (iPhone, iPad or Mac), make a **shared album** and add photos (or open one you already have).
2. Open the album's sharing settings (the people icon) and turn **Public Website** on.
3. Choose **Share Link** / **Copy Link**. It looks like `https://www.icloud.com/sharedalbum/#B0...` or `https://www.icloud.com/shared/...`.

**Treat that link like a password.** Anyone who has it can see the album. Don't post it, and don't commit it anywhere.

Then on your computer:

```bash
cd server
cp config.example.json config.json     # config.json is git-ignored
# edit config.json: paste the link into "albumUrl"; set "screen" if your frame is not 1280x800
node server.js
```

Wait a minute; the log says `album synced: N items`. Try `curl localhost:8090/frame/manifest`.
No album? Put `.jpg` files (letters, digits, `-` and `_` in the names) in `server/data/photos/` and leave `albumUrl` empty.

Keep the server running whenever the frame should update (a Raspberry Pi, a NAS, or an always-on computer; `launchd` on macOS or a `systemd` service on Linux both work). Give the computer a fixed address in your router.

*Notes:* both link formats are supported. The newer `icloud.com/shared/...` links were tested; the older `sharedalbum/#...` path is ported from
the same approach but **has not been tested** by the author. These are Apple's undocumented web endpoints and may change without notice.

## Step 1: back up the frame's own app and settings (do this first)

These commands copy files **from your own frame to your own computer**, for you to restore from later. They are for personal use. Do not share or upload them: they are Skylight's software, not part of this project.

```bash
mkdir -p ~/frame-backup && cd ~/frame-backup
adb shell pm list packages -f | grep -i -E "sky|watchdog"      # find the package names and APK paths
# for each package P listed above (on the tested frame: a system app, one self-updated copy, and a watchdog):
adb shell pm path P                                             # prints one or more /path/to/base.apk lines
adb pull /path/printed/above ./P-1.apk                          # repeat for every path
adb shell pm list packages > packages.txt
adb shell getprop > getprop.txt
for t in system secure global; do adb shell settings list $t > settings-$t.txt; done
adb shell dumpsys package P > dumpsys-P.txt
```

Do not copy Wi-Fi password files. Keep this folder.

## Step 2: the one-time USB step (turn on Wi-Fi ADB that survives reboots)

With the USB cable still connected:

```bash
adb shell setprop persist.adb.tcp.port 5555
adb reboot
```

Find the frame's IP address in your router's device list (give it a fixed address there), unplug USB, wait about a minute, then:

```bash
adb connect <FRAME-IP>:5555
adb -s <FRAME-IP>:5555 shell getprop persist.adb.tcp.port     # should print 5555
```

From here on **everything is done over Wi-Fi**; the cable is not needed again. *Undo:* `adb shell setprop persist.adb.tcp.port ""` and reboot (note that turning it off means you need the USB cable again to turn it back on).

## Step 3: build and install the app (Wi-Fi)

```bash
cd app
./setup-sdk.sh                                   # one time: downloads the compiler and Android build tools (~100 MB)
./push.sh <FRAME-IP> <SERVER-COMPUTER-IP>        # builds, signs with YOUR new key, installs over Wi-Fi, points the app at your server
```

`build.sh` creates your own signing key in `~/.photoframe-signing` the first time. **Back it up and keep it private.** A later update only installs if it is signed with the same key. No key is included in this repository.
*Undo:* `adb -s <FRAME-IP>:5555 uninstall com.example.photoframe`. (Change the app ID in `app/AndroidManifest.xml`, `src/.../MainActivity.java` and `push.sh` if you want your own.)

## Step 4: keep the screen on and switch off the old app (Wi-Fi)

```bash
F=<FRAME-IP>:5555
adb -s $F shell settings put global stay_on_while_plugged_in 3      # screen stays on while plugged in
adb -s $F shell pm disable-user com.skylight                        # use the package names you found in step 1
adb -s $F shell pm disable-user skylight.watchdog                   # and any watchdog/helper package
adb -s $F shell pm list packages -d                                 # shows what is disabled
adb -s $F reboot
```

Nothing is uninstalled; the old app can come back at any time. After the reboot the frame should start straight into the photo app (it registers itself as the home screen).

*Undo:*
```bash
adb -s $F shell settings put global stay_on_while_plugged_in 0
adb -s $F shell pm enable com.skylight        # and the other packages
adb -s $F reboot
```
Note the old app may come back in its *updated* version, not the one you started with. Your backup in step 1 has both.

## Using it

- **Swipe** left/right: next / previous photo. The 45 second timer restarts.
- **Tap** anywhere: show/hide the clock (the choice is remembered).
- **Videos** play muted over their still frame; a round button (bottom left) turns sound on for that video only.
- **Landscape** photos zoom to fill the screen (proportions kept, edges trimmed); **portrait** photos stay whole over soft blurred bars.
- **Night** (22:00–06:00): a little darker.
- To change anything, edit `app/src/.../MainActivity.java` (the constants at the top) and run `./push.sh <FRAME-IP>` again.

## Security warning: open ADB on your home network

Step 2 leaves **ADB listening on the frame with no password**. On this kind of device that is a **root shell**: anyone on the same network can install software on it, read it, or wipe it. It cannot be reached from the internet unless you forward port 5555 (never do that), but everything and everyone on your Wi-Fi can reach it.

- Put the frame on its **own network** (a guest network or IoT VLAN) and allow only the server computer to reach port 5555 and 8090 on it. A firewall rule between devices on the *same* network does not work; it needs a separate network.
- Don't share the Wi-Fi password casually; don't forward port 5555; keep your router updated.
- If that is not acceptable to you, do **not** do step 2: the app itself needs only Wi-Fi to the server, and you can use USB for every update instead (the build and install steps are the same, run `adb install -r app/build/photoframe.apk`; the server address is set with `adb shell am start -n com.example.photoframe/.MainActivity --es server http://<SERVER-IP>:8090`).
- The photo server has no password either; anyone on your network can read your photos from it. Run it only on a network you trust.

## Known limits

- Tested on one frame (1280×800, 1 GB RAM, Android 5.1.1). Other devices may differ.
- Very large photos (over about 6 megapixels or 4096 px) are decoded at lower resolution on the frame, because of its memory and GPU limits. The files themselves are not changed.
- Sound output from the frame was not tested.
- Apple's endpoints are unofficial and may change.

## Using Claude (Claude Code) to walk you through it

See [`docs/CLAUDE_PROMPT.md`](docs/CLAUDE_PROMPT.md) for a ready-to-paste prompt that makes Claude list every step with its undo, back up first, and wait for your OK before it changes anything on the frame.

## License

MIT. See `LICENSE`.
