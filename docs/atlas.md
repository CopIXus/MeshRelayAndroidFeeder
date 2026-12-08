# Atlas managed configuration

The feeder reads Android managed app restrictions (MDM / Atlas device-owner).

| Key | Type | Meaning |
|-----|------|---------|
| `feeder_config_json` | string | Full feeder JSON (same shape as `config.example.json`) |
| `feeder_config_url` | string | HTTPS URL that returns that JSON |
| `console_password` | string | Console password for phone + LAN Setup |

On `APPLICATION_RESTRICTIONS_CHANGED`, the app applies the JSON, retunes sticks, and reloads any open Setup UI. A later Save from the phone or web Setup page can replace that config; the System card shows the last source (`From phone`, `From web`, or `From Atlas`).

## USB host for SDR sticks

Config JSON does **not** grant USB access. On Atlas / Knox phones, push USB default access for package `com.copix.meshrelayandroidfeeder` with every stick VID/PID (hex), for example Airspy Mini `1d50`/`60a1`, Airspy R2 `1d50`/`60a2`, RTL-SDR `0bda`/`2832` and `0bda`/`2838`. Also allow USB host (OTG) and leave the USB exception list empty or include vendor-specific (VEN). Live and `GET /api/audio` report each stick’s grant state; the app cannot call Knox itself.
