# Mesh Relay Android Feeder

<p align="center">
  <img src="docs/images/icon.png" alt="Mesh Relay Android Feeder" width="220" />
</p>

Receive-only SDR feeder that runs entirely on an Android phone or tablet. It demodulates analog NFM and conventional digital voice on the device, then logs into [MeshRelay Server](https://github.com/RyanR3/MeshRelayServer) as LMR gateway users (optional Zello inject is a second login to the same server).

This project does **not** transmit RF. Transmit capability is reserved for a later, explicitly armed path.

**Repos:** [github.com/CopIXus/MeshRelayAndroidFeeder](https://github.com/CopIXus/MeshRelayAndroidFeeder)

## How it links up

<p align="center">
  <img src="docs/images/architecture-feed-flow.jpg" alt="SDR sticks to Android feeder to MeshRelay Server to listeners" width="900" />
</p>

USB SDR sticks (RTL-SDR / Airspy) stream IQ into the APK. The phone demodulates, gates tones, encodes Opus, and opens MRS1 sessions into MeshRelay Server. From there audio reaches agency mesh / LMR bridges, optional Zello, and TAK where configured.

## On-device receive pipeline

<p align="center">
  <img src="docs/images/feed-pipeline.jpg" alt="Frequencies to planner to demod to Opus MRS1" width="900" />
</p>

## What lives in the APK

- USB host for RTL-SDR and Airspy (Mini / R2)
- Multi-channel NFM, CTCSS/DCS gate, hang / preroll, MDC unit IDs
- Conventional DMR talkgroup routing (trunked P25 follows in the same app)
- Opus framing and MRS1 sessions to MeshRelay Server
- Auto-assign: uses the fewest attached sticks that cover your frequency list; spare sticks show as **Not needed**
- On-device Live / Setup screens and the same console on port **8820** for LAN or Tailscale
- Atlas managed configuration (`feeder_config_json` / `feeder_config_url`)
- Boot start + foreground service

The shipped app starts **empty**. Add your own channels, servers, and TAK settings from the phone Setup page, the web Setup page, or an Atlas JSON push. Placeholders in examples are not a real system.

## Requirements

- Android 9+ (API 28), arm64 preferred
- USB OTG / host with a **powered** hub that can charge the phone while SDRs stream
- MeshRelay Server LMR bridges for each feed
- Optional: Tailscale from the Play Store for remote console access

## Build

```bash
./gradlew :app:assembleDebug
```

Application ID: `com.copix.meshrelayandroidfeeder`

Install `app/build/outputs/apk/debug/meshrelayandroidfeeder-<version>.apk` (or the APK from [Releases](https://github.com/CopIXus/MeshRelayAndroidFeeder/releases)). Open the app once so USB permission and battery exemption prompts can complete. Console: `http://<device-ip>:8820/`.

### Self-update

From **1.1** onward the app checks [GitHub Releases](https://github.com/CopIXus/MeshRelayAndroidFeeder/releases) on launch (about every 12 hours) and from **About → Check for updates**. When a newer tagged release with an APK asset is published, it can download and open the Android installer. Allow “install unknown apps” for this package when prompted.

## Configure

1. Set a console password in Setup → System (or via Atlas).
2. Add channels and MeshRelay feeds, or **Upload JSON** using [config.example.json](config.example.json).
3. Plug in sticks. Receivers auto-assign; pills report **In use**, **Not needed**, or **Needs another …**.
4. Save. The open phone UI and any open browser reload the same config.

Atlas app restrictions:

| Key | Purpose |
|-----|---------|
| `feeder_config_json` | Full config JSON |
| `feeder_config_url` | HTTPS URL returning JSON |
| `console_password` | Console password |

## Related projects

- [MeshRelay Server](https://github.com/RyanR3/MeshRelayServer) — voice mesh / LMR bridges / Zello egress
- [MeshRelayFeeder](https://github.com/CopIXus/MeshRelayFeeder) — Linux / Pi host option (rtl_airband + SDRTrunk). This Android app does not require it.

## License

[PolyForm Noncommercial 1.0.0](LICENSE). Free to use. You may not charge for this software.

Required Notice: Copyright CopIX (https://copix.us)
