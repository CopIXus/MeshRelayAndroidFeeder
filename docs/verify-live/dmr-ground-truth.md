# DMR ground truth (pre-1.42 install)

## Live site (1.41, Airspy @ ~154.14 mixed)

- 155.415 (Paty): sync_count high (2700+), lc_hits = 0 over long window
- 155.685 (Milligan): sync_count = 0

Interpretation: RF energy and BS voice sync correlation fire on Paty; link-control never lands.
That points at demodulator/symbol timing/LC path (Phase 2), not an empty channel.

Reference decode (after 1.42 capture):

```
docker run --rm -v /path:/work dmr_replay /work/eliz-pd.wav
# optional: dsd-fme -i eliz-pd.wav -n -f dmr
```

If reference recovers TG1/TG4 on the same WAV our replay fails, keep refining demod.
If reference also fails, treat as RF/site (antenna, stick, interference).
