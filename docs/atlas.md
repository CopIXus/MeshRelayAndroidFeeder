# Atlas managed configuration

The feeder reads Android managed app restrictions (MDM / Atlas device-owner).

| Key | Type | Meaning |
|-----|------|---------|
| `feeder_config_json` | string | Full feeder JSON (same shape as `config.example.json`) |
| `feeder_config_url` | string | HTTPS URL that returns that JSON |
| `console_password` | string | Console password for phone + LAN Setup |

On `APPLICATION_RESTRICTIONS_CHANGED`, the app applies the JSON, retunes sticks, and reloads any open Setup UI. A later Save from the phone or web Setup page can replace that config; the System card shows the last source (`From phone`, `From web`, or `From Atlas`).
