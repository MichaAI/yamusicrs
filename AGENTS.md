# Interface copy

- Give every menu section a short, visible description of what users can find or change there.

# Audio changes

- When changing source selection, decoding, DSP, transitions, volume, export, or output routing, check the impact on bit-perfect playback and update the shared guide in `crates/core/src/audio/bit_perfect.rs`. Distinguish processing that applies throughout an active segment from processing that depends on the track, settings, or a playback event. Keep the output notes accurate for Android and PipeWire.
