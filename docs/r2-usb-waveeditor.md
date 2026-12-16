# R2: Why WaveEditor sees the USB mic on DUDU7 when OboeTester and Kmic don't

Tags: `[CONFIRMED]` = checked against primary source (AOSP android13-release source, vendor page, local dexdump). `[HIGH]` = strong inference from confirmed facts. `[MED]` = plausible or common, not verified for this unit. `[DEVICE]` = needs one ADB check on the user's DUDU7.

---

## 0. Bottom line (read this first)

1. **WaveEditor ships its own userspace USB audio driver.** It does not need Android's audio stack. `[CONFIRMED]` Sound-Base Audio's own page lists two driver choices in the app: **"WaveEditor USB Input"**, a custom driver over `UsbManager`/usbfs, and **"System USB Audio"**, the normal Android path. Version 1.93 says it "re-adds support for USB recording previously lost after Android Oreo" and lists "new improvements to the USB driver itself, including device preferred sample rate, better buffer management". This is the same model as extreamsd's USB Audio Recorder PRO, whose developer says "we wrote our own USB driver … it's not part of Android … you can only record from within this app."
2. **OboeTester lists only devices that AudioPolicy has connected.** `[CONFIRMED]` `AudioDeviceSpinner.java` fills its list only from `AudioManager.registerAudioDeviceCallback(...)`. If the USB mic is missing there, Android's `AudioService`/`AudioPolicyManager` never registered `AUDIO_DEVICE_IN_USB_DEVICE`/`_HEADSET`.
3. **Kmic is the strongest evidence.** `[HIGH]` A plain `AudioRecord` with `MIC`/`VOICE_RECOGNITION`/`DEFAULT` source needs no device picker. The default AudioPolicy engine prefers `USB_HEADSET`/`USB_DEVICE` over `BUILTIN_MIC` whenever a USB input is connected. So if Android had published the USB mic, Kmic and OboeTester's "Unspecified" device would **both have used it automatically**. They didn't, so on this unit **the USB mic is invisible at the AudioPolicy level**. WaveEditor almost certainly recorded through its own "WaveEditor USB Input" driver.
4. **The 250 ms OboeTester round-trip was the built-in (DSP or analog) mic path, not USB.** `[HIGH]` Re-measure USB latency only after Android publishes the device, or with our own direct driver.
5. **`com.syu.ms` does not intercept USB audio.** `[CONFIRMED]` (string scan of `ms.dexdump`, §3). The block is in the Android framework or audio-policy config, or in a setting. The cause is one of four, and §4 has a 30-second ADB triage that tells them apart:
   - **A.** `Settings.Secure.usb_audio_automatic_routing_disabled=1` ("Disable USB audio routing" in Developer options), possibly set by the ROM. Head-unit vendors have a motive: stop DVR cameras with mics, dongles and USB DACs from taking over car audio. `[MED]`
   - **B.** The Unisoc/FYT `audio_policy_configuration.xml` has no `usb` module, or its `usb` module has no **input** `mixPort`/`devicePort`. `setWiredDeviceConnectionState` then fails with "could not find HW module" and the device is dropped. `[MED]`
   - **C.** **Single-device mode.** Android 13 hard-codes `mIsSingleMode = true` in `UsbAlsaManager`, so only **one** USB ALSA device is published at a time: the most recently attached one. Another USB audio function on the unit can take that slot after the mic, for example a DVR or front camera with a UAC mic, a CarPlay/AA dongle exposing UAC, or a hub with a codec. The mic is then never published. `[CONFIRMED mechanism]` `[DEVICE]` (whether such a device exists on this unit)
   - **D.** A **race or jack check** in `UsbAlsaManager.usbDeviceAdded()`. It scans `/proc/asound` once. If `snd-usb-audio` has not registered the card yet, it returns silently and never retries (Android 14 added `waitForAlsaDevice`). Also, if the card has an "… Input Jack" control that reads 0, the input is reported as disconnected. `[CONFIRMED code path]` `[MED]` (how often it triggers). FYT units power-cycle USB on every ACC-on, so a race would recur on every wake.
6. **The product answer is a dual-path design.** Use the HAL path when Android publishes the device **and** `getRoutedDevice()` confirms it. Otherwise use our own usbfs UAC driver, which is what WaveEditor and USB Audio Recorder PRO do. Details are in §6.

---

## 1. WaveEditor (`io.sbaud.wavstudio`): how it gets the mic

- `[CONFIRMED]` (sbaud.io page "WaveEditor USB Microphone Support", updated Jan 2023):
  - USB input arrived in 1.0.24 as a custom driver: "should work … with class compliant audio devices … The mic's default configuration is used with a preferred 44.1kHz sample rate."
  - 1.93: "re-adds support for USB recording previously lost after Android Oreo … improvements to the USB driver itself, including device preferred sample rate, better buffer management, and support for mics that have built-in audio outputs."
  - User comments name the two in-app options, **"WaveEditor USB Input"** (own driver) and **"System USB Audio"**. Some phones work only with one of them. Users also report an app-specific USB permission dialog: "the app immediately requests permission to access the device", "authorize the application to access CODEC".
  - The vendor tells users to **enable "Disable USB audio routing"** in Developer options when playback breaks with the mic attached. So WaveEditor's own driver works **even with Android USB routing disabled**. Disabling routing is what keeps Android's audio stack from treating the mic's headphone output as the system sink.
- `[HIGH]` What the custom driver must do (standard pattern, same as extreamsd and libusb-on-Android):
  1. Request permission with `UsbManager.requestPermission`, then `openDevice()` and get the fd.
  2. Call `claimInterface(intf, force=true)`. This runs `USBDEVFS_DISCONNECT`, which detaches `snd-usb-audio`. The ALSA card disappears, and Android drops the device if it had published it.
  3. Parse `getRawDescriptors()`, pick the AudioStreaming alt setting, and set the sample rate with a class `SET_CUR`.
  4. Submit **isochronous** IN URBs natively with `ioctl(USBDEVFS_SUBMITURB/REAPURB)` on the fd. Java `UsbRequest` cannot do isochronous transfers. `libusb_wrap_sys_device()` (libusb 1.0.23+) is the common shortcut.
- Implication: WaveEditor proves the **kernel, host controller and isochronous scheduling on the DUDU7 USB port work for this mic**. Only Android's audio-policy publication is missing. `[HIGH]`
- Optional check: in WaveEditor, open Settings → USB microphone driver. If "System USB Audio" fails there while "WaveEditor USB Input" works, causes A to D are confirmed. `[DEVICE]`

## 2. OboeTester and Kmic: why they can't see it

- `[CONFIRMED]` OboeTester `apps/OboeTester/.../audio_device/AudioDeviceSpinner.java` uses only `mAudioManager.registerAudioDeviceCallback(...)`, filtered by direction. It has no `UsbManager` path, so it cannot list a device that AudioPolicy doesn't know about.
- `[CONFIRMED]` (AOSP A13 `UsbAlsaDevice.updateWiredDeviceConnectionState`) A USB input becomes visible only when `AudioService.setWiredDeviceConnectionState(DEVICE_IN_USB_DEVICE or DEVICE_IN_USB_HEADSET, card/device address)` runs and the policy accepts it. Every other app follows this path.
- Kmic: I found no Android app called "Kmic" in public stores, only an iOS "Bluetooth Microphone – K mic". It is probably a sideloaded or regional karaoke app. Like all mic-to-speaker karaoke apps (Mic To Speaker, Live Echo Mic and others), it uses `AudioRecord`/Oboe with the default device. `[MED]` As point 0.3 explains, it would have picked up USB automatically if Android had published it. `[HIGH]`
- Low-probability alternative: the mic was listed as "USB headset" or with an odd product name and was missed. Check OboeTester's input spinner for **any** `USB*` entry. `[DEVICE]`

## 3. DUDU7 / FYT / `com.syu.ms` findings (local `ms.dexdump`)

`[CONFIRMED]` Scan of all 19.5k const-strings in `com.syu.ms`:
- **No** `usb_audio_automatic_routing_disabled`, **no** `AudioManager.getDevices`/`TYPE_USB_*` handling, and **no** `setPreferredDevice` or `AudioDeviceInfo` use. `ACTION_USB_AUDIO_DEVICE_PLUG` appears only as a framework constant. FYT's MCU service does **not** manage USB audio routing.
- USB-related code that does exist:
  - `k0.dr$g.onReceive` listens to `USB_DEVICE_ATTACHED/DETACHED` and sends an MCU/canbus status frame `{227,193,3,attached,m,l}`. This is a USB-present indicator for the car side, not audio.
  - It reads `ro.fyt.usb_enable` (config key 172), and `ro.lsec7731.UsbHdPort` → `ToolsJni.setUsbIndex(0, port)`, which chooses which physical port is the "HD" or host port. `[MED]` That could explain different behaviour between USB ports (§4, step 6).
  - It checks `/sys/bus/usb/devices/1-1` (logs "存在/不存在", exists / does not exist) when deciding a USB mode. Bus 1, port 1 is probably the internal hub. `[MED]`
- The vendor mic path is entirely DSP-side: `dspmic`, `persist.dspmic.gain[R]`, `persist.audio.mic.senstivity`, `sys.lsec.dmicMono`, "Write 7870normal dmicmono", `/sys/lsec_iom/lsec_txz_mic/{inout,value}`. All of it targets the built-in or harness mic through the AK7739, not USB.
- Public web: I found no FYT/DUDU-specific documentation or forum thread on USB mic routing. The only FYT mic thread on XDA (Navifly 7862) covers internal versus harness mics that are always on. Treat FYT's USB audio-policy state as `[DEVICE]`.

## 4. ADB triage on the DUDU7 (run in order; each step separates the causes)

```sh
# 0) Kernel side: did snd-usb-audio bind and create a card?
adb shell cat /proc/asound/cards           # expect a 'USB-Audio' card N "... at usb-xxxx-1.x, full speed"
adb shell 'for c in /proc/asound/card*; do echo $c; cat $c/usbbus $c/stream0 2>/dev/null; done'
adb shell ls -l /dev/snd/                  # pcmC<N>D0c must exist for capture
#   No USB card → kernel lacks snd-usb-audio, or the driver is blocked. Only the direct usbfs path can work (no detach needed).

# 1) Cause A: the routing-disabled setting
adb shell settings get secure usb_audio_automatic_routing_disabled   # 1 = cause A
# Fix: set it to 0, then UNPLUG AND REPLUG the mic (AOSP FIXME: a change is not applied to an already-connected device)
adb shell settings put secure usb_audio_automatic_routing_disabled 0

# 2) What UsbHostManager/UsbAlsaManager think (single-mode selection, other USB audio devices)
adb shell dumpsys usb | sed -n '/USB Host State/,$p' | head -120
#   Look for the ALSA device list. More than one USB audio device listed while the mic is not selected → cause C.

# 3) Did AudioService and AudioPolicy accept it?
adb shell dumpsys audio | grep -iE 'usb|wired' | head -40          # setWiredDeviceConnectionState events
adb shell dumpsys media.audio_policy | grep -iE 'usb|Module|USB Device In|USB Headset In' | head -60
#   No 'usb' HW module, or no 'USB Device In' devicePort → cause B
adb shell 'ls /vendor/etc/audio* /odm/etc/audio* 2>/dev/null; grep -il usb /vendor/etc/audio*policy*.xml /vendor/etc/audio/*.xml 2>/dev/null'
adb shell 'ls /vendor/lib*/hw/ | grep -iE "audio\.(usb|primary)"; ls /vendor/lib*/hw/android.hardware.audio* 2>/dev/null'

# 4) Live log while replugging the mic
adb logcat -c; adb logcat -v time | grep -iE 'UsbHostManager|UsbAlsaManager|UsbAlsaDevice|UsbAlsaJack|APM|AudioPolicy|could not find HW module|usb_audio|audio_hw_usb'
#   "USB Audio Device Added" / "INPUT JACK connected: false" → cause D (jack)
#   No UsbAlsaManager line after "Added device" → cause D (card not found yet = race) or cause A (silent return)
#   "could not find HW module" / setDeviceConnectionState error → cause B

# 5) Microphone privacy toggle (Android 13 also gates USB permission for audio-capture devices)
adb shell cmd sensor_privacy is-sensor-privacy-enabled 0 microphone 2>/dev/null

# 6) Port topology: full-speed mic behind the internal hub? Other devices sharing the transaction translator?
adb shell 'for d in /sys/bus/usb/devices/*; do [ -f $d/idVendor ] && echo "$d $(cat $d/idVendor):$(cat $d/idProduct) $(cat $d/speed 2>/dev/null)M $(cat $d/product 2>/dev/null)"; done'
adb shell 'ls -l /sys/bus/usb/devices/*:*/driver 2>/dev/null | grep -i snd'   # which interfaces snd-usb-audio owns
adb shell getprop | grep -iE 'usb|lsec7731|fyt.usb'
```

Expected fixes by cause:
- **A:** set the value to 0 and replug. The setting may be a ROM default that comes back after reboot `[DEVICE]`. If it does, the app must use the direct path.
- **B:** needs an `audio_policy_configuration.xml` edit (root or Magisk overlay, ROM change) to include `usb_audio_policy_configuration.xml` with a "USB Device In"/"USB Headset In" `devicePort` and an input `mixPort`. Not fixable by a normal app, so use the direct path.
- **C:** unplug or disable the other USB audio function (DVR mic, dongle), or plug the mic in **last**. Single mode always selects the most recently added device.
- **D:** replug after boot or wake. If it recurs on every ACC wake, use the direct path.

## 5. What happens in Android 13 when routing is disabled (exact semantics)

`[CONFIRMED]` (AOSP android13-release `UsbAlsaManager.selectAlsaDevice`):
```java
int isDisabled = Settings.Secure.getInt(..., USB_AUDIO_AUTOMATIC_ROUTING_DISABLED, 0);
if (isDisabled != 0) return;      // alsaDevice.start() is never called
```
- `alsaDevice.start()` is what calls `setWiredDeviceConnectionState(...)` for input and output. With routing disabled, **AudioPolicy never learns about the device**, so:
  - `AudioManager.getDevices(GET_DEVICES_INPUTS)` contains **no** `TYPE_USB_DEVICE`/`TYPE_USB_HEADSET`. AudioFlinger is not refusing anything; the device simply doesn't exist for it.
  - The kernel still binds `snd-usb-audio`, so `/proc/asound/cardN` and `/dev/snd/pcmCND0c` exist. Normal apps can't open them (SELinux `audio_device`).
  - `UsbManager.getDeviceList()` **still lists the device**. `UsbHostManager` adds it before calling `UsbAlsaManager`, and the setting does not affect that. **The direct usbfs path still works.** This matches WaveEditor's advice to disable routing when using its driver.
- `[CONFIRMED]` FIXME in the same file: changing the setting while a device is attached does nothing until the device is replugged.
- `[HIGH]` Since Android 12 (targetSdk ≥ 31), apps **cannot read** `@hide` Secure keys like this one. `Settings.Secure.getInt` throws `SecurityException` ("keys annotated with @hide are restricted to system_server and system apps"). The app has to infer cause A from symptoms (§6.2) or ask the user to run the ADB line.
- `[CONFIRMED]` Other gates in the same A13 path:
  - `isDeviceDenylisted()` covers only 2 Sony output PIDs (not relevant).
  - `mIsSingleMode = true` is hard-coded (cause C).
  - `AlsaCardsParser.findCardNumFor()` returns null, with no retry, if the card isn't in `/proc/asound` yet (cause D race).
  - `UsbAlsaJackDetector` reads "… Input Jack" mixer controls. They exist only on UAC2/UAC3 devices with connector controls, and a 0 hides the input (cause D jack).
  - Microphone sensor privacy blocks USB permission for `getHasAudioCapture()` devices.

## 6. Making our app always find and drive the USB mic on the DUDU7

### 6.1 Path selection
1. **HAL path (preferred when available):** list `AudioManager.getDevices(GET_DEVICES_INPUTS)` for `TYPE_USB_DEVICE`, `TYPE_USB_HEADSET` and `TYPE_USB_ACCESSORY`, and keep a callback registered. Open AAudio/Oboe with `setDeviceId`, or `AudioRecord.setPreferredDevice`.
   - **Always verify** with `getRoutedDevice()`/`AAudioStream_getDeviceId()` after start. Routing can silently fall back to `BUILTIN_MIC`, which is exactly the OboeTester trap. `[HIGH]`
   - Also check `AudioManager.getActiveRecordingConfigurations()` to see which device is actually feeding us.
2. **Direct path (fallback, or forced by the user):** use it when `UsbManager.getDeviceList()` has a device with an AudioStreaming interface (class 1, subclass 2) carrying an **IN isochronous** endpoint, and no USB `AudioDeviceInfo` exists. Run our own UAC1/UAC2 capture over usbfs, and send output to the car speakers through AAudio on the primary HAL.
3. Show the user one status line: "USB mic: Android path / Direct path / not found (reason)".

### 6.2 Diagnosing in-app (no root)
- USB device present with an audio IN interface, but no Android USB input → "Android hides it (routing disabled / policy / single-mode)". Offer the direct path and show the ADB command `settings put secure usb_audio_automatic_routing_disabled 0` plus "replug".
- Several UAC-capable devices on `UsbManager` (camera, dongle) → warn about single mode and suggest plugging the mic last. `[HIGH]`
- Keep a "USB Audio Doctor" export with:
  - `getRawDescriptors()` hex for each device;
  - the AudioDeviceInfo list;
  - routed device;
  - per-channel RMS from a 2 s capture;
  - ISO packet stats: sizes, zero-length packets, errors.

### 6.3 Permissions and persistence
- Add an `<intent-filter>` for `USB_DEVICE_ATTACHED` with `res/xml/device_filter.xml` (`<usb-device class="1" />`) on the main activity. The user can then tick "Use by default for this USB device", so there is no dialog after each ACC wake (FYT re-enumerates USB on wake). `[HIGH]`
- Hold `RECORD_AUDIO`. Android 13 also blocks USB permission for audio-capture devices if mic privacy is on. `[CONFIRMED]`
- Claiming with `force=true` **detaches `snd-usb-audio`**: the ALSA card disappears for every other app (Assistant, BT-call mic if routed there) until replug or re-attach. Try `USBDEVFS_IOCTL{ifno, USBDEVFS_CONNECT}` on release to give the device back. SELinux ioctl allowlisting for `untrusted_app` on `usb_device` is `[DEVICE]`; if it is denied, tell the user to replug. `[MED]`
- For class `SET_CUR`/`GET_*` with recipient=interface (Feature Unit, UAC2 clock) the **AudioControl interface must also be claimed**. usbfs `checkintf()` refuses control transfers to an interface owned by another driver. Claim AC plus the chosen AS interface with force. **Do not claim the HID interface** of composite mics.

### 6.4 Raw UAC capture: real-world failure modes and fixes

| Issue | Seen on | Fix |
|---|---|---|
| Isochronous transfers impossible from Java | all | Native `USBDEVFS_SUBMITURB` (`USBDEVFS_URB_TYPE_ISO`) on `getFileDescriptor()`, or `libusb_wrap_sys_device`. Keep 4–8 URBs in flight × 1–2 ms of packets each for low latency. `[CONFIRMED]` |
| Wrong alt setting or zero-bandwidth alt 0 | all | Parse `AS_GENERAL` + `FORMAT_TYPE_I` per alt, choose channels/bit depth/rate, call `setInterface()`. Some devices want rate set **after** the alt is selected, some before; try after, then retry before. `[MED]` |
| UAC1 rate `SET_CUR` STALLs | single-rate cheap mics (GeneralPlus, JMTek, some Jieli) | `bmRequestType 0x22, bRequest 0x01, wValue 0x0100, wIndex=EP addr, 3 bytes`. On STALL or a single discrete rate in the descriptor, ignore and use the native rate. `[HIGH]` |
| UAC2 clock | HS mics (newer Rode/Shure/Fifine, DJI/Hollyland receivers on some firmware) | `0x21, CUR, CS_SAM_FREQ (0x0100), wIndex=(clockID<<8)|AC ifnum, 4 bytes`. Follow Clock Selector → Source; read back with `GET_CUR`; check `RANGE` first. `[HIGH]` |
| Silence or very low level | C-Media CM108/119 headsets, Jieli/AB wireless receivers, generic "USB PnP" mics | Feature Unit: `SET_CUR MUTE=0`. Read `GET_MIN/MAX/RES` for `VOLUME` (signed 1/256 dB) and set 0 dB or about 80 %. Some STALL `GET_RES`, so assume 1/256. Disable FU AGC if present. Android's USB HAL never touches these, so a "fresh" device keeps its power-on default. `[HIGH]` |
| 24-bit formats | Rode NT-USB+/Mini, Shure, DJI and Hollyland receivers, Fifine 24-bit models | `bSubframeSize 3` → **S24_3LE** packed; UAC2 `bSubslotSize 4/bBitResolution 24` → S32 container, MSB-aligned. Convert to float. `[HIGH]` |
| "Stereo" mono mics | Blue Yeti, AT2020USB+, dual-TX wireless receivers (TX1=L, TX2=R), cheap mics with signal on L only | Measure RMS per channel for about 1 s. Sum the active channels, or pick one; offer "L / R / L+R". `[HIGH]` |
| Variable packet size | all 44.1 kHz (44/45 frames) and async endpoints | Read `iso_frame_desc[i].actual_length`. Never assume nominal size. Allocate `wMaxPacketSize` per packet. `[CONFIRMED]` |
| High-speed timing | UAC2 HS mics | Interval = 2^(bInterval−1) microframes. `wMaxPacketSize` bits 11–12 = extra transactions. Packets per ms = 8 / interval. `[CONFIRMED]` |
| Start-up zero-length packets or junk | many | Discard the first 20–50 ms; tolerate zero-length packets as silence rather than errors. `[MED]` |
| Composite HID + audio + speaker | 2.4 GHz karaoke receivers (Jieli/AB/Actions), USB headsets | Claim only AC and the capture AS. Leave HID; optionally read volume/mute buttons later. If the device stays silent while its speaker AS is idle (rare firmware quirk), open the playback alt with silence. `[MED]` |
| Hub/TT bandwidth | full-speed mic behind a single-TT hub shared with a DVR camera or dongle (common FYT harness hubs) | ENOSPC/EINVAL on submit, or periodic dropouts → try a lower-bandwidth alt (mono/16-bit) or a different physical port. `ro.lsec7731.UsbHdPort` suggests the ports are not equivalent. `[MED]` `[DEVICE]` |
| Kernel driver re-grab | all | Some Android builds re-probe after `releaseInterface`. Keep the fd open for the session and handle `USB_DEVICE_DETACHED`. `[MED]` |

### 6.5 Mic types to test (car and karaoke reality) `[MED]`
- **Generic cheap USB mics and adapters** ("USB PnP Sound Device", C-Media CM108/CM119/CM6533, GeneralPlus 1b3f, JMTek 0c76): UAC1 full-speed, 44.1/48 kHz, 16-bit, mono, often HID buttons. Usually work via usbfs once the FU is unmuted.
- **Podcast mics** (Fifine K669/K678, Blue Yeti/Snowball, AT2020USB+, Samson Q2U, Rode NT-USB): mostly UAC1 48 kHz 16-bit, stereo on some. Newer "+" models are UAC2 HS with 24-bit.
- **Wireless lavalier USB-C receivers** (DJI Mic/Mic 2, Hollyland Lark, Boya BY-WM/BY-M1 Pro USB, AliExpress "K9" types): 48 kHz, 16- or 24-bit, often stereo with one transmitter per channel. Some need USB-C OTG only, so try the DUDU7 USB-C port versus the USB-A harness ports.
- **2.4 GHz karaoke wireless dual mics with USB-A receiver** (Jieli/Actions chips): UAC1 48 kHz 16-bit stereo (mic A=L, mic B=R) + speaker + HID. This is the most likely karaoke product, and the HID+speaker composite rules above apply.

---

## 7. Next steps (priority)
1. Run the §4 triage on the DUDU7 with the mic plugged in. It decides A/B/C/D in under a minute. `[DEVICE]`
2. If A: set the value to 0, replug, re-run OboeTester. The USB input should appear, and you can then measure real USB round-trip latency.
3. Whatever the result, build the direct usbfs path (§6). FYT ACC-wake re-enumeration and ROM defaults make the HAL path unreliable on head units, and WaveEditor proves the hardware path works.

## Sources
- WaveEditor USB Microphone Support (Sound-Base Audio): https://sbaud.io/wavstudio-usb-microphone-support/
- KVR listing, WaveEditor features: https://www.kvraudio.com/product/waveeditor-for-android-audio-recorder-and-editor-by-sound-base-audio-llc
- USB Audio Recorder PRO, own-driver statements: https://groups.google.com/g/audiotool-discussion-group/c/0qyVMFq27RA , https://samsontech.zendesk.com/hc/en-us/articles/218312037
- AOSP A13 `UsbAlsaManager.java`, `UsbAlsaDevice.java`, `UsbHostManager.java`, `UsbUserPermissionManager.java`, `AlsaCardsParser.java`, `com_android_server_UsbAlsaJackDetector.cpp` (android13-release); A14 `UsbAlsaManager.waitForAlsaDevice`: https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android13-release/services/usb/java/com/android/server/usb/
- OboeTester `AudioDeviceSpinner.java`: https://github.com/google/oboe/blob/main/apps/OboeTester/app/src/main/java/com/mobileer/audio_device/AudioDeviceSpinner.java
- Android USB digital audio docs: https://source.android.com/docs/core/audio/usb
- "Disable USB audio routing" developer option explainer: https://honor.com/uk/club/topicdetail/tips-tricks-what-is-the-purpose-of-disable-usb-audio-routing-in/topicid-10665
- Samsung dev forum, USB mic in `/proc/asound/cards` but not in AudioManager inputs: https://forum.developer.samsung.com/t/unable-to-detect-usb-microphone-most-of-the-times/8019
- XDA FYT 7862 mic behaviour: https://forum.xda-developers.com/t/medeke-navifly-7862.4248969/post-88283983
- Local: `com.syu.ms` dexdump string and code scan (`k0.dr$g`, `chip.Chip`, `module.sound.C7738NOR7870`, `module.sound.C7604`)
