use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::thread::{self, Thread};
use std::time::{Duration, Instant};

use cavacore_rs::{CavaConfig, CavaPlan};
use parking_lot::Mutex;
use rtrb::{Consumer, Producer, RingBuffer};
use serde::{Deserialize, Serialize};

pub const MIN_BARS: u8 = 8;
pub const MAX_BARS: usize = 32;
pub const MAX_SMOOTHING: u8 = 90;
const UPDATES_HZ: u32 = 60;
const BUFFER_HOPS: usize = 16;
const INPUT_POLL: Duration = Duration::from_millis(6);
const FADE_START: Duration = Duration::from_millis(40);
const FADE_DURATION: Duration = Duration::from_millis(240);

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct SpectrumParams {
    pub bars: u8,
    /// Сглаживание CAVA в процентах.
    pub smoothing: u8,
    pub autosens: bool,
}

impl Default for SpectrumParams {
    fn default() -> Self {
        Self {
            bars: MAX_BARS as u8,
            smoothing: 30,
            autosens: true,
        }
    }
}

impl SpectrumParams {
    pub fn validated(self) -> Self {
        Self {
            bars: self.bars.clamp(MIN_BARS, MAX_BARS as u8),
            smoothing: self.smoothing.min(MAX_SMOOTHING),
            ..self
        }
    }
}

#[derive(Clone, Copy)]
pub struct SpectrumFrame {
    pub levels: [f32; MAX_BARS],
    pub count: usize,
}

impl SpectrumFrame {
    pub fn levels(&self) -> &[f32] {
        &self.levels[..self.count]
    }
}

#[derive(Default)]
struct State {
    params: SpectrumParams,
    stream: u64,
    revision: u64,
    worker: Option<Thread>,
    latest: Option<(Instant, [f32; MAX_BARS])>,
}

#[derive(Default)]
pub(super) struct Spectrum {
    enabled: AtomicBool,
    state: Mutex<State>,
}

impl Spectrum {
    pub(super) fn configure(&self, enabled: bool, params: SpectrumParams) {
        let mut state = self.state.lock();
        let params = params.validated();
        if state.params != params || self.enabled.load(Ordering::Relaxed) != enabled {
            state.latest = None;
            state.params = params;
            state.revision = state.revision.wrapping_add(1);
            self.enabled.store(enabled, Ordering::Relaxed);
            if let Some(worker) = &state.worker {
                worker.unpark();
            }
        }
    }

    pub(super) fn read(&self) -> SpectrumFrame {
        let state = self.state.lock();
        let levels = state.latest.map_or([0.0; MAX_BARS], |(time, levels)| {
            // Поток может остановиться на паузе. Продолжаем отпускать столбики по времени.
            let fade = time.elapsed().saturating_sub(FADE_START).as_secs_f32() / FADE_DURATION.as_secs_f32();
            levels.map(|level| level * (1.0 - fade.clamp(0.0, 1.0)))
        });
        SpectrumFrame {
            levels,
            count: state.params.bars as usize,
        }
    }

    pub(super) fn input(self: &Arc<Self>, rate: u32, channels: usize) -> Option<Input> {
        let hop = rate.div_ceil(UPDATES_HZ).max(1) as usize;
        let (pcm, consumer) = RingBuffer::new(hop * BUFFER_HOPS);
        let batch = Arc::new(AtomicUsize::new(0));
        let worker_batch = batch.clone();
        let mut state = self.state.lock();
        state.latest = None;
        if let Some(previous) = state.worker.take() {
            previous.unpark();
        }
        state.stream = state.stream.wrapping_add(1);
        let stream = state.stream;
        let spectrum = self.clone();
        let worker = match thread::Builder::new().name("spectrum".into()).spawn(move || {
            #[cfg(target_os = "android")]
            super::priority::background_work_priority();
            spectrum.run(
                consumer,
                stream,
                rate,
                if channels == 2 { 2 } else { 1 },
                hop,
                &worker_batch,
            );
        }) {
            Ok(worker) => worker.thread().clone(),
            Err(err) => {
                tracing::warn!(%err, "не удалось запустить анализатор спектра");
                return None;
            }
        };
        state.worker = Some(worker.clone());
        Some(Input {
            pcm,
            spectrum: self.clone(),
            channels,
            batch,
            _wake: WakeOnDrop(worker),
        })
    }

    fn run(
        &self,
        mut pcm: Consumer<[f32; 2]>,
        stream: u64,
        rate: u32,
        channels: usize,
        hop: usize,
        batch: &AtomicUsize,
    ) {
        let mut samples = Vec::with_capacity(hop * channels);
        let mut plan = None;
        let mut plan_revision = None;
        let mut last_frame: Option<Instant> = None;
        let mut cadence = Cadence::new(rate, hop);
        while !pcm.is_abandoned() {
            let (params, revision, enabled) = {
                let state = self.state.lock();
                if state.stream != stream {
                    return;
                }
                (state.params, state.revision, self.enabled.load(Ordering::Relaxed))
            };
            if !enabled {
                if let Ok(chunk) = pcm.read_chunk(pcm.slots()) {
                    chunk.commit_all();
                }
                plan = None;
                plan_revision = None;
                last_frame = None;
                cadence.next = None;
                thread::park();
                continue;
            }

            let now = Instant::now();
            if let Some(deadline) = cadence.wait_until(now, pcm.slots(), batch.load(Ordering::Relaxed)) {
                thread::park_timeout(deadline.saturating_duration_since(Instant::now()));
                continue;
            }
            if let Ok(chunk) = pcm.read_chunk(hop) {
                let expired = last_frame.is_some_and(|time| time.elapsed() > FADE_START + FADE_DURATION);
                if expired || plan_revision != Some(revision) {
                    plan = build_plan(params, rate, channels);
                    plan_revision = Some(revision);
                }
                let time = Instant::now();
                last_frame = Some(time);
                if let Some(plan) = &mut plan {
                    samples.clear();
                    samples.extend(chunk.into_iter().flat_map(|frame| {
                        // CAVA калибрует чувствительность по амплитуде 16-битного PCM.
                        frame.into_iter().take(channels).map(
                            |v| {
                                if v.is_finite() { f64::from(v) * 32768.0 } else { 0.0 }
                            },
                        )
                    }));
                    let levels = analyze(plan, &samples);
                    let mut state = self.state.lock();
                    if state.stream == stream && state.revision == revision {
                        state.latest = Some((time, levels));
                    }
                } else {
                    chunk.commit_all();
                }
            }
        }
    }
}

struct Cadence {
    hop: usize,
    interval: Duration,
    next: Option<Instant>,
}

impl Cadence {
    fn new(rate: u32, hop: usize) -> Self {
        Self {
            hop,
            interval: Duration::from_secs_f64(hop as f64 / f64::from(rate.max(1))),
            next: None,
        }
    }

    fn wait_until(&mut self, now: Instant, available: usize, batch: usize) -> Option<Instant> {
        if let Some(next) = self.next {
            if now < next {
                return Some(next);
            }
            if available >= self.hop {
                self.next = Some((next + self.interval).max(now + self.interval / 2));
                return None;
            }
        }

        // AAudio может отдавать несколько окон за раз. Накопим одну такую порцию
        // перед запуском и дадим следующему колбэку запас в один интервал.
        let prefill = batch.clamp(self.hop * 2, self.hop * (BUFFER_HOPS / 2));
        self.next = (available >= prefill).then_some(now + self.interval);
        Some(self.next.unwrap_or(now + INPUT_POLL))
    }
}

pub(super) struct Input {
    pcm: Producer<[f32; 2]>,
    spectrum: Arc<Spectrum>,
    channels: usize,
    batch: Arc<AtomicUsize>,
    // Поля уничтожаются по порядку, поэтому поток просыпается после закрытия PCM-кольца.
    _wake: WakeOnDrop,
}

struct WakeOnDrop(Thread);

impl Drop for WakeOnDrop {
    fn drop(&mut self) {
        self.0.unpark();
    }
}

impl Input {
    pub(super) fn push(&mut self, samples: &[f32]) {
        if samples.is_empty() || !self.spectrum.enabled.load(Ordering::Relaxed) {
            return;
        }
        let frames = samples.len() / self.channels;
        if frames > self.batch.load(Ordering::Relaxed) {
            self.batch.store(frames, Ordering::Relaxed);
        }
        let count = frames.min(self.pcm.slots());
        if let Ok(chunk) = self.pcm.write_chunk_uninit(count) {
            let recent = &samples[(frames - count) * self.channels..];
            chunk.fill_from_iter(recent.chunks_exact(self.channels).map(|frame| {
                if let [left, right] = frame {
                    [*left, *right]
                } else {
                    [frame.iter().sum::<f32>() / self.channels as f32, 0.0]
                }
            }));
        }
    }
}

fn build_plan(params: SpectrumParams, rate: u32, channels: usize) -> Option<CavaPlan> {
    let high_cutoff_freq = (rate / 2).min(16_000);
    if high_cutoff_freq < 2 {
        return None;
    }
    let config = CavaConfig {
        bars: u32::from(params.bars),
        rate,
        channels: channels as u32,
        autosens: params.autosens,
        noise_reduction: f64::from(params.smoothing) / 100.0,
        low_cutoff_freq: 40.min(high_cutoff_freq - 1),
        high_cutoff_freq,
    };
    match config.build() {
        Ok(plan) => Some(plan),
        Err(err) => {
            tracing::warn!(%err, rate, "не удалось настроить анализатор спектра");
            None
        }
    }
}

fn analyze(plan: &mut CavaPlan, samples: &[f64]) -> [f32; MAX_BARS] {
    let bars = plan.bars();
    let stereo = plan.channels() == 2;
    let output = plan.execute(samples);
    let mut levels = [0.0; MAX_BARS];
    for (i, level) in levels[..bars].iter_mut().enumerate() {
        let value = if stereo {
            output[i].max(output[i + bars])
        } else {
            output[i]
        };
        *level = if value.is_finite() {
            value.clamp(0.0, 1.0) as f32
        } else {
            0.0
        };
    }
    levels
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn callback_batches_are_consumed_at_a_steady_rate() {
        let rate = 48_000;
        let hop = rate as usize / UPDATES_HZ as usize;
        for batch in [192, 4_096, 4_800] {
            let mut cadence = Cadence::new(rate, hop);
            let start = Instant::now();
            let mut next_input = start;
            let input_interval = Duration::from_secs_f64(batch as f64 / f64::from(rate));
            let mut available = 0;
            let mut last_output: Option<Instant> = None;
            let mut outputs = 0;

            for ms in 0..2_000 {
                let now = start + Duration::from_millis(ms);
                if now >= next_input {
                    available += batch;
                    next_input += input_interval;
                    assert!(available <= hop * BUFFER_HOPS);
                }
                if cadence.wait_until(now, available, batch).is_none() {
                    available -= hop;
                    if let Some(last) = last_output {
                        assert!((16..=17).contains(&(now - last).as_millis()), "batch {batch}");
                    }
                    last_output = Some(now);
                    outputs += 1;
                }
            }

            assert!(outputs >= 118, "batch {batch}: {outputs} updates");
        }
    }

    #[test]
    fn cava_distinguishes_bass_and_treble_without_cancelling_stereo() {
        let rate = 48_000;
        let hop = (rate / UPDATES_HZ) as usize;
        let params = SpectrumParams {
            smoothing: 0,
            autosens: false,
            ..SpectrumParams::default()
        };
        let run_tone = |hz: f64| {
            let mut plan = build_plan(params, rate, 2).unwrap();
            let mut levels = [0.0; MAX_BARS];
            let mut samples = Vec::with_capacity(hop * 2);
            for block in 0..20 {
                samples.clear();
                for i in block * hop..(block + 1) * hop {
                    let value = (std::f64::consts::TAU * hz * i as f64 / f64::from(rate)).sin() * 8192.0;
                    samples.extend([value, -value]);
                }
                levels = analyze(&mut plan, &samples);
            }
            levels
                .iter()
                .copied()
                .enumerate()
                .max_by(|a, b| a.1.total_cmp(&b.1))
                .unwrap()
        };

        let (bass, bass_level) = run_tone(80.0);
        let (treble, treble_level) = run_tone(5_000.0);
        assert!(bass_level > 0.01 && treble_level > 0.01);
        assert!(bass < MAX_BARS / 3 && treble > 2 * MAX_BARS / 3);
    }

    #[test]
    fn new_bar_count_and_expired_frame_are_reflected_in_core_output() {
        let spectrum = Spectrum::default();
        spectrum.configure(
            true,
            SpectrumParams {
                bars: 12,
                ..SpectrumParams::default()
            },
        );
        assert_eq!(spectrum.read().levels(), &[0.0; 12]);

        let expired = Instant::now() - FADE_START - FADE_DURATION;
        spectrum.state.lock().latest = Some((expired, [1.0; MAX_BARS]));
        assert_eq!(spectrum.read().levels(), &[0.0; 12]);
    }
}
