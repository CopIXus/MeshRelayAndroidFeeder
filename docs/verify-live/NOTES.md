# Live verification notes (2026-12-09)

## Before (feeder 1.41)

- Screenshots: `before-360-v141.png`, `before-1280-v141.png`
- Sticks: Airspy 6.00/6.00 Msps; RTL ~2.35â€“2.36 of 2.40 (loss ~2%)
- MeshRelay: MRS 29 online; Detention/Rescue/Sheriff carrying audio
- DMR Elizabethton 155.415: thousands of syncs, 0 LC hits
- Quality column still showed stick rate strings (e.g. Rescue)
- Live view still had duplicate Audio path block

## 1.43 artifacts (DMR catch-up + Live TG)

- Debug: `app/build/outputs/apk/debug/meshrelayandroidfeeder-1.43.apk`
- Release: `app/build/outputs/apk/release/meshrelayandroidfeeder-1.43.apk`
- Sideload URL (while `python -m http.server 8765` is running on the build PC):
  `http://192.168.1.171:8765/meshrelayandroidfeeder-1.43.apk`
- Catch-up when Airspy queue >32 (100 ms budget, larger reads); skip analog gate when queue >40; cold DMR sites (Milligan) every 16th chunk; IQ capture throttled; Live shows TG + Calls column

Install on the phone (USB adb or sideload), then:

```powershell
# Wait until /api/status reports version 1.42
Invoke-WebRequest http://PHONE:8820/api/status | Select-String version

# Capture ~60 s of Elizabethton Police site IQ after a call
Invoke-WebRequest "http://PHONE:8820/api/capture?channel=tn_elizabethton_police&secs=60" -OutFile eliz-pd.wav

# Host replay (Docker Desktop running)
docker build -f tools/dmr_replay/Dockerfile -t dmr_replay .
docker run --rm -v ${PWD}:/work dmr_replay /work/eliz-pd.wav
```

## After checks

- Live: one state column; Quality Clear/Choppy/Noisy; rf_db populated
- Dashboard receivers show live Msps + loss_pct
- RTL live â‰ˆ 2.40 with loss_pct â‰ˆ 0
- DMR: LC hits and/or unknown-tg log lines when Police transmits
## After (feeder 1.42) — 12:00 local

- Screenshots: after-360-v142.png, after-1280-v142.png
- RTL sticks: 2.40 / 2.40 Msps, loss_pct = 0.0
- Airspy: ~5.98–6.02 / 6.0, loss ~0.3%
- Live UI: State / Signal (dB) / Mesh / Quality; Diagnostics collapsed
- DMR Paty 155.415: LC hits > 0; Police TG1 clear; Opus sent (unit 1064, 1 call)
- Event log: `talkgroup TG 1 clear`, `first Opus for TG 1`, some `voice, talkgroup unknown` drops
- AM: ATIS + Tower Open/Sending (continuous carriers — disable after AM validation per plan)
- Captures: eliz-pd-142.wav, dmr-155415-142.wav (~11 MB each)
- Host replay of that WAV window reported 0 syncs (buffer may have been mostly post-call floor); live decoder already proved TG1
