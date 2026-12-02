//! Параметрический эквалайзер в потоке вывода (каскад peaking-биквадов).
//!
//! Эквалайзер с нулевыми усилениями и выключенный пропускает звук без единой операции
//! (bit-perfect сохраняется).

use std::f32::consts::PI;

/// Настройки эквалайзера: центры полос (Гц) и усиления (дБ).
#[derive(Debug, Clone, PartialEq)]
pub struct EqParams {
    pub enabled: bool,
    pub freqs: Vec<f32>,
    pub gains: Vec<f32>,
}

impl Default for EqParams {
    fn default() -> Self {
        Self {
            enabled: false,
            freqs: eq_freqs(10),
            gains: vec![0.0; 10],
        }
    }
}

impl EqParams {
    fn active(&self) -> bool {
        self.enabled && self.gains.iter().any(|g| g.abs() > 0.05)
    }
}

/// `n` центров полос, логарифмически от 31 Гц до 16 кГц (для 10 — классические октавы).
pub fn eq_freqs(n: usize) -> Vec<f32> {
    if n == 10 {
        return vec![31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0];
    }
    let n = n.max(1);
    (0..n)
        .map(|i| {
            let t = if n == 1 { 0.5 } else { i as f32 / (n - 1) as f32 };
            31.0 * (16000.0f32 / 31.0).powf(t)
        })
        .collect()
}

#[derive(Clone, Copy, Default)]
struct Biquad {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
}

impl Biquad {
    fn peaking(rate: f32, freq: f32, gain_db: f32, q: f32) -> Option<Self> {
        if gain_db.abs() < 0.05 || freq >= rate * 0.45 {
            return None;
        }
        let a = 10f32.powf(gain_db / 40.0);
        let w = 2.0 * PI * freq / rate;
        let alpha = w.sin() / (2.0 * q);
        let cw = w.cos();
        let a0 = 1.0 + alpha / a;
        Some(Self {
            b0: (1.0 + alpha * a) / a0,
            b1: (-2.0 * cw) / a0,
            b2: (1.0 - alpha * a) / a0,
            a1: (-2.0 * cw) / a0,
            a2: (1.0 - alpha / a) / a0,
        })
    }
}

#[derive(Clone, Copy, Default)]
struct State {
    z1: f32,
    z2: f32,
}

/// Эквалайзер одного потока вывода (состояние фильтров по каналам).
pub struct Equalizer {
    rate: f32,
    channels: usize,
    filters: Vec<Biquad>,
    state: Vec<State>,
    version: u32,
    on: bool,
}

impl Equalizer {
    pub fn new(rate: u32, channels: usize) -> Self {
        Self {
            rate: rate as f32,
            channels: channels.max(1),
            filters: Vec::new(),
            state: Vec::new(),
            version: u32::MAX,
            on: false,
        }
    }

    pub fn configure(&mut self, p: &EqParams, version: u32) {
        self.version = version;
        self.on = p.active();
        let n = p.freqs.len().max(1) as f32;
        // Ширина полосы ~ расстояние между соседними центрами: Q из числа полос на 9 октав.
        let q = (n / 9.0 * 1.2).clamp(0.7, 4.0).max(0.9) * 1.0;
        self.filters = p
            .freqs
            .iter()
            .zip(&p.gains)
            .filter_map(|(f, g)| Biquad::peaking(self.rate, *f, *g, q))
            .collect();
        self.state.resize(self.filters.len() * self.channels, State::default());
        self.state.iter_mut().for_each(|s| *s = State::default());
    }

    pub fn version(&self) -> u32 {
        self.version
    }

    pub fn process(&mut self, buf: &mut [f32]) {
        if !self.on || self.filters.is_empty() {
            return;
        }
        let ch = self.channels;
        for frame in buf.chunks_exact_mut(ch) {
            for (c, s) in frame.iter_mut().enumerate() {
                let mut x = *s;
                for (i, f) in self.filters.iter().enumerate() {
                    let st = &mut self.state[i * ch + c];
                    let y = f.b0 * x + st.z1;
                    st.z1 = f.b1 * x - f.a1 * y + st.z2;
                    st.z2 = f.b2 * x - f.a2 * y;
                    x = y;
                }
                *s = x.clamp(-1.0, 1.0);
            }
        }
    }
}
