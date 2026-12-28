# Catr USB (Android wrapper)

Small Android app that loads the plotter page in a WebView and gives it a working
USB-serial connection to a CH340 adapter.

## Why it exists

Chrome on Android can open the CH340 device but cannot claim its interface:
`NetworkError: Unable to claim interface`. Android's `ch341` kernel driver owns the
interface and a web page is not allowed to detach it. An app can: Android's USB host
API claims an interface with `force = true`, which detaches the kernel driver.

## How it works

- `MainActivity` loads the page (default `https://bo95-tech.github.io/catr-diag/`,
  changeable from the gear button) in a WebView.
- `app/src/main/assets/catr-usb-shim.js` is injected into the page before its own
  scripts run. It installs a WebUSB-compatible `navigator.usb` backed by the native
  bridge, so the page's existing WebUSB code path works unchanged. In a normal
  browser the shim does nothing and the page keeps using real WebUSB.
- `UsbBridge` exposes `window.CatrUSB` to the page (`connect`, `claim`, `release`,
  `controlOut`, `controlIn`, `bulkOut`, `bulkIn`, `close`, `info`) implemented with
  `UsbManager`, `UsbDeviceConnection.claimInterface(iface, true)`, `controlTransfer`
  and `bulkTransfer`.
- Line coding (baud rate, 8N1, DTR/RTS) is applied for CH340, FTDI and CP210x on
  connect; the page's own control transfers still pass through afterwards.

## Install

Download `CatrUSB-1.0.apk` from the release, allow "install unknown apps" for the app
you download with, open the APK and install. The first time you tap connect, Android
asks for permission to access the USB device - allow it.

## Build

The APK is built by GitHub Actions (`.github/workflows/build.yml`) and attached to the
`v1.0.0` release. To build locally, with the Android SDK installed:

```
gradle assembleDebug
```
