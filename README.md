# OM - ACCESS
An alternative to OI.Share / OM Image Share

A tiny Android app that does most of what OI.Share does, but actually works on phones from 2020 onward (Android 10+). Pull photos and videos off your camera, watch them, use live view, and shoot remotely.

Built and tested on an original E-M1. It should work with any camera the original app supports. If yours doesn't, open an issue.

## How to use
1. Download the APK [here](https://github.com/GradientNine/Om-Access/raw/apk/om-access.apk) and install it
2. On your camera, set Wi-Fi Connect Settings to **Private**, then start the Wi-Fi connection
3. Tap the boxes, gallery, or live view in the app and scan the QR code on the camera's screen
4. That's it. Next time it reconnects on its own, no QR code needed

## Screenshots

<p>
  <img src="docs/screenshots/home.webp" width="32%" alt="Home">
  <img src="docs/screenshots/gallery.webp" width="32%" alt="Gallery">
  <img src="docs/screenshots/live-view.webp" width="32%" alt="Live view">
</p>

## FAQ

**Is this vibecoded?**

Yes. Next question.

<br>

**Why should I use this then?**

The original app didn't work on my phone, so I made this. It's built for performance and compatibility with nothing extra. The APK is literally under 300 KB.

It barely asks for anything: no storage, photos, location or Wi-Fi permissions. The only things it asks for are the camera (just for scanning the QR code, and you can type the Wi-Fi details instead) and notifications (to show progress while saving). If so inclined, you could deny both permissions and use the app anyways.

It also looks nice.

<br>

**Where is geotagging?**

![OPSEC level: bro....](docs/opsec.png)

<br>

**Where is editing?**

Download the RAW and edit it in a proper app.

<br>

**Why is X animation broken/janky?**

While I did clean up anything I personally saw in testing, I did not give it a super comprehensive once over. Open an issue if you want it fixed.

<br>

**Will you maintain this?**

I mean, probably. I use it with my E-M1 every time I'm out shooting, and I'm unemployed, so it's not like I have anything better to do.

Even if I died right after finishing this README, the app would work just fine as this app and all the compatible cameras have been deprecated for a while (unless Google does something).

<br>

## Building it yourself

Needs JDK 17 and the Android SDK (platform 35). Put `sdk.dir=...` in `local.properties`, then:

```bash
./gradlew :app:assembleRelease
```

Your build is signed with the debug key, so it won't install over the APK above (uninstall that first). `sim/fake_camera.py` is a fake camera to test against without one, and `cli/` runs the same camera code on a computer.

## License

[0BSD](LICENSE): do whatever you want with it. (The fonts aren't mine, so they aren't included in that.)

*Not affiliated with OM Digital Solutions or Olympus.*
