//! Audio analysis for Sylla. This path decodes a second copy of the source and never
//! feeds samples back into the playback decoder or output.

use color_eyre::eyre::{Result, bail, eyre};
use rustfft::{FftPlanner, num_complex::Complex};
use std::collections::HashMap;
use symphonia::core::codecs::audio::AudioDecoderOptions;
use symphonia::core::errors::Error as SymError;
use symphonia::core::formats::probe::Hint;
use symphonia::core::formats::{FormatOptions, TrackType};
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;

use crate::audio::Source;

pub const WINDOW_FRAMES: usize = 599;
pub const FEATURE_WIDTH: usize = 160;
pub const LOGITS_WIDTH: usize = 921;

#[derive(Debug, Clone)]
pub struct FeatureWindow {
    pub values: Vec<f32>,
    /// Model frames to keep from this overlapping window.
    pub keep_from: usize,
    pub keep_to: usize,
}

#[derive(Debug, Clone)]
pub struct Alignment {
    pub line_times_ms: Vec<u64>,
    pub word_times_ms: Vec<Vec<u64>>,
    pub word_start_utf16: Vec<Vec<u32>>,
}

/// CTC forced alignment for plain lyric rows. Returns one start time per input row.
pub fn align_lines(logits: &[f32], frames: usize, lines: &[String], vocab: &HashMap<String, u32>) -> Result<Alignment> {
    if frames == 0 || logits.len() < frames * LOGITS_WIDTH {
        bail!("not enough CTC logits");
    }
    let blank = 0u32;
    let delimiter = *vocab.get("|").ok_or_else(|| eyre!("tokenizer has no word delimiter"))?;
    let mut tokens = vec![delimiter];
    let mut line_token_indices = vec![None; lines.len()];
    let mut word_token_indices = vec![Vec::new(); lines.len()];
    let mut word_start_utf16 = vec![Vec::new(); lines.len()];
    for (line_index, line) in lines.iter().enumerate() {
        let mut pieces: Vec<Vec<u32>> = Vec::new();
        let mut remainder = line.as_str();
        let mut start = 0;
        for word in line.split_whitespace() {
            let offset = remainder.find(word).expect("word comes from the same line");
            start += remainder[..offset].encode_utf16().count();
            let text = word.to_lowercase().replace('’', "'");
            let chars: Vec<u32> = text
                .trim_matches('\'')
                .chars()
                .filter_map(|ch| vocab.get(&ch.to_string()).copied())
                .collect();
            if !chars.is_empty() {
                pieces.push(chars);
                word_start_utf16[line_index].push(start as u32);
            }
            start += word.encode_utf16().count();
            remainder = &remainder[offset + word.len()..];
        }
        if pieces.is_empty() {
            continue;
        }
        if tokens.len() > 1 {
            tokens.push(delimiter);
        }
        for (word, chars) in pieces.into_iter().enumerate() {
            if word > 0 {
                tokens.push(delimiter);
            }
            word_token_indices[line_index].push(tokens.len());
            tokens.extend(chars);
        }
        line_token_indices[line_index] = word_token_indices[line_index].first().copied();
    }
    if tokens.len() == 1 {
        bail!("text contains no tokens from the Sylla vocabulary");
    }
    tokens.push(delimiter);
    if tokens.contains(&blank) || tokens.iter().any(|&token| token as usize >= LOGITS_WIDTH) {
        bail!("Sylla vocabulary is incompatible with the model output");
    }
    let repeated = tokens.windows(2).filter(|pair| pair[0] == pair[1]).count();
    if frames < tokens.len() + repeated {
        bail!("text is longer than the available CTC sequence");
    }
    let states = tokens.len() * 2 + 1;
    let mut previous = vec![f32::NEG_INFINITY; states];
    let mut current = vec![f32::NEG_INFINITY; states];
    previous[0] = logits[0];
    previous[1] = logits[tokens[0] as usize];
    let mut back = vec![0u8; frames * states];
    for frame in 1..frames {
        let row = &logits[frame * LOGITS_WIDTH..(frame + 1) * LOGITS_WIDTH];
        for state in 0..states {
            let label = if state % 2 == 0 { blank } else { tokens[state / 2] };
            let mut best = previous[state];
            let mut step = 0u8;
            if state > 0 && previous[state - 1] > best {
                best = previous[state - 1];
                step = 1;
            }
            if state > 1 && state % 2 == 1 && label != tokens[state / 2 - 1] && previous[state - 2] > best {
                best = previous[state - 2];
                step = 2;
            }
            current[state] = best + row[label as usize];
            back[frame * states + state] = step;
        }
        std::mem::swap(&mut previous, &mut current);
    }
    let mut state = if previous[states - 1] > previous[states - 2] {
        states - 1
    } else {
        states - 2
    };
    if !previous[state].is_finite() {
        bail!("no finite CTC alignment");
    }
    let mut starts = vec![None; tokens.len()];
    for frame in (0..frames).rev() {
        if state % 2 == 1 {
            starts[state / 2] = Some(frame);
        }
        if frame > 0 {
            state = state.saturating_sub(back[frame * states + state] as usize);
        }
    }
    if starts.iter().any(Option::is_none) {
        bail!("CTC alignment could not cover every token");
    }
    let at = |index: usize| starts[index].map(|frame| (frame as u64) * 20).unwrap_or(0);
    let mut line_time = 0;
    let line_times_ms = line_token_indices
        .into_iter()
        .map(|index| {
            if let Some(index) = index {
                line_time = at(index);
            }
            line_time
        })
        .collect();
    Ok(Alignment {
        line_times_ms,
        word_times_ms: word_token_indices
            .into_iter()
            .map(|indices| indices.into_iter().map(at).collect())
            .collect(),
        word_start_utf16,
    })
}

/// Decode a separate audio source to mono PCM at 16 kHz for analysis.
pub fn decode_mono_16k(source: Source) -> Result<Vec<f32>> {
    let media = source.open()?;
    let mut hint = Hint::new();
    if let Some(ext) = source.extension_hint() {
        hint.with_extension(&ext);
    }
    let mut reader = symphonia::default::get_probe()
        .probe(
            &hint,
            MediaSourceStream::new(media, Default::default()),
            FormatOptions::default(),
            MetadataOptions::default(),
        )
        .map_err(|e| eyre!("audio probe: {e}"))?;
    let track = reader
        .default_track(TrackType::Audio)
        .ok_or_else(|| eyre!("audio stream missing"))?;
    let track_id = track.id;
    let params = track
        .codec_params
        .as_ref()
        .and_then(|p| p.audio())
        .ok_or_else(|| eyre!("audio parameters missing"))?
        .clone();
    let input_rate = params.sample_rate.ok_or_else(|| eyre!("unknown audio sample rate"))?;
    let channels = params.channels.as_ref().map(|c| c.count()).unwrap_or(2).max(1);
    let mut decoder = symphonia::default::get_codecs()
        .make_audio_decoder(&params, &AudioDecoderOptions::default())
        .map_err(|e| eyre!("audio decoder: {e}"))?;
    let mut interleaved = Vec::<f32>::new();
    let mut mono = Vec::<f32>::new();
    loop {
        let packet = match reader.next_packet() {
            Ok(Some(packet)) => packet,
            Ok(None) => break,
            Err(SymError::IoError(e)) if e.kind() == std::io::ErrorKind::UnexpectedEof => break,
            Err(e) => bail!("audio read: {e}"),
        };
        if packet.track_id != track_id {
            continue;
        }
        let decoded = match decoder.decode(&packet) {
            Ok(decoded) => decoded,
            Err(e) => bail!("audio decode: {e}"),
        };
        interleaved.resize(decoded.samples_interleaved(), 0.0);
        decoded.copy_to_slice_interleaved(&mut interleaved);
        mono.extend(
            interleaved
                .chunks_exact(channels)
                .map(|frame| frame.iter().sum::<f32>() / channels as f32),
        );
    }
    if mono.is_empty() {
        bail!("audio contains no samples");
    }
    Ok(if input_rate == 16_000 {
        mono
    } else {
        resample_sinc(&mono, input_rate, 16_000)
    })
}

/// Prepare overlapping Sylla feature windows from a separate analysis source.
pub fn extract_features(source: Source) -> Result<Vec<FeatureWindow>> {
    let mel = log_mel(&decode_mono_16k(source)?);
    if mel.len() < 2 {
        bail!("audio is too short for Sylla");
    }
    let frames: Vec<f32> = mel
        .chunks_exact(2)
        .flat_map(|pair| pair[0].iter().chain(pair[1].iter()).copied())
        .collect();
    Ok(feature_windows(&frames))
}

fn feature_windows(frames: &[f32]) -> Vec<FeatureWindow> {
    let count = frames.len() / FEATURE_WIDTH;
    let overlap = 100;
    let step = WINDOW_FRAMES - overlap;
    let mut result = Vec::new();
    for start in (0..count).step_by(step) {
        let valid = (count - start).min(WINDOW_FRAMES);
        let keep_from = if start == 0 { 0 } else { overlap };
        if valid <= keep_from {
            break;
        }
        let mut values = vec![0.0; WINDOW_FRAMES * FEATURE_WIDTH];
        let from = start * FEATURE_WIDTH;
        let len = valid * FEATURE_WIDTH;
        values[..len].copy_from_slice(&frames[from..from + len]);
        result.push(FeatureWindow {
            values,
            keep_from,
            keep_to: valid,
        });
    }
    result
}

fn resample_sinc(input: &[f32], from: u32, to: u32) -> Vec<f32> {
    const PHASES: usize = 256;
    const TAPS: usize = 64;
    let cutoff = (to as f64 / from as f64).min(1.0) * 0.95;
    let table: Vec<[f64; TAPS]> = (0..=PHASES)
        .map(|phase| {
            let frac = phase as f64 / PHASES as f64;
            let mut row = [0.0; TAPS];
            let mut sum = 0.0;
            for (i, coefficient) in row.iter_mut().enumerate() {
                let distance = i as f64 - 31.0 - frac;
                let window = 0.42
                    + 0.5 * (std::f64::consts::PI * distance / 32.0).cos()
                    + 0.08 * (2.0 * std::f64::consts::PI * distance / 32.0).cos();
                let scaled = cutoff * distance;
                let sinc = if scaled.abs() < 1e-9 {
                    1.0
                } else {
                    (std::f64::consts::PI * scaled).sin() / (std::f64::consts::PI * scaled)
                };
                *coefficient = if distance.abs() < 32.0 {
                    cutoff * sinc * window
                } else {
                    0.0
                };
                sum += *coefficient;
            }
            if sum.abs() > 1e-12 {
                row.iter_mut().for_each(|c| *c /= sum);
            }
            row
        })
        .collect();
    let len = (input.len() as u64 * to as u64 / from as u64) as usize;
    (0..len)
        .map(|i| {
            let x = i as f64 * from as f64 / to as f64;
            let center = x.floor() as isize;
            let phase = (x - center as f64) * PHASES as f64;
            let phase0 = (phase as usize).min(PHASES - 1);
            let blend = phase - phase0 as f64;
            let row0 = &table[phase0];
            let row1 = &table[phase0 + 1];
            let mut sample = 0.0;
            for tap in 0..TAPS {
                let coefficient = row0[tap] + (row1[tap] - row0[tap]) * blend;
                let at = (center + tap as isize - 31).clamp(0, input.len() as isize - 1) as usize;
                sample += input[at] as f64 * coefficient;
            }
            sample as f32
        })
        .collect()
}

fn log_mel(wave: &[f32]) -> Vec<[f32; 80]> {
    const NFFT: usize = 512;
    const FRAME: isize = 400;
    const HOP: usize = 160;
    let frame_count = wave.len().div_ceil(HOP);
    let filters = mel_filters();
    let mut planner = FftPlanner::<f32>::new();
    let fft = planner.plan_fft_forward(NFFT);
    let window: Vec<f32> = (0..FRAME as usize)
        .map(|i| {
            let hann = 0.5 - 0.5 * (2.0 * std::f32::consts::PI * i as f32 / (FRAME as f32 - 1.0)).cos();
            hann.powf(0.85)
        })
        .collect();
    let mut all = Vec::with_capacity(frame_count);
    let mut input = vec![Complex::new(0.0f32, 0.0); NFFT];
    let mut scratch = vec![Complex::new(0.0f32, 0.0); fft.get_inplace_scratch_len()];
    let mut samples = [0.0; FRAME as usize];
    let mut power = [0.0; NFFT / 2 + 1];
    for f in 0..frame_count {
        let start = f as isize * HOP as isize - FRAME / 2;
        for (i, sample) in samples.iter_mut().enumerate() {
            let at = start + i as isize;
            *sample = wave.get(at as usize).copied().unwrap_or(0.0);
        }
        let mean = samples.iter().sum::<f32>() / FRAME as f32;
        let mut previous = if start > 0 { wave[(start - 1) as usize] } else { 0.0 };
        for i in 0..FRAME as usize {
            let current = samples[i] - mean;
            let emphasized = current - 0.97 * previous;
            input[i] = Complex::new(emphasized * window[i], 0.0);
            previous = current;
        }
        input[FRAME as usize..].fill(Complex::new(0.0, 0.0));
        fft.process_with_scratch(&mut input, &mut scratch);
        for (power, bin) in power.iter_mut().zip(&input) {
            *power = bin.norm_sqr();
        }
        let mut row = [0.0f32; 80];
        for (m, (first, weights)) in filters.iter().enumerate() {
            let energy = power[*first..].iter().zip(weights).map(|(p, w)| p * w).sum::<f32>();
            row[m] = energy.max(1e-10).ln();
        }
        all.push(row);
    }
    // SeamlssM4T normalizes each mel channel over the utterance (sample std + epsilon).
    for m in 0..80 {
        let mean = all.iter().map(|r| r[m] as f64).sum::<f64>() / all.len() as f64;
        let variance =
            all.iter().map(|r| (r[m] as f64 - mean).powi(2)).sum::<f64>() / (all.len().saturating_sub(1).max(1) as f64);
        let scale = (variance.sqrt() + 1e-7) as f32;
        for row in &mut all {
            row[m] = (row[m] - mean as f32) / scale;
        }
    }
    all
}

fn mel_filters() -> Vec<(usize, Vec<f32>)> {
    let hz_to_mel = |hz: f64| 1127.0 * (1.0 + hz / 700.0).ln();
    let mel_to_hz = |mel: f64| 700.0 * ((mel / 1127.0).exp() - 1.0);
    let lo = hz_to_mel(20.0);
    let hi = hz_to_mel(8000.0);
    let points: Vec<f64> = (0..82).map(|i| mel_to_hz(lo + (hi - lo) * i as f64 / 81.0)).collect();
    (0..80)
        .map(|m| {
            let mut filter = [0.0f32; 257];
            for (bin, value) in filter.iter_mut().enumerate() {
                let hz = bin as f64 * 16000.0 / 512.0;
                let left = (hz - points[m]) / (points[m + 1] - points[m]);
                let right = (points[m + 2] - hz) / (points[m + 2] - points[m + 1]);
                *value = left.min(right).max(0.0) as f32;
            }
            let first = filter.iter().position(|&w| w > 0.0).unwrap_or(0);
            let end = filter.iter().rposition(|&w| w > 0.0).map_or(first, |last| last + 1);
            (first, filter[first..end].to_vec())
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_cover_each_frame_once() {
        for count in [1, 499, 500, 598, 599, 600, 1098, 1099] {
            let frames: Vec<_> = (0..count).flat_map(|frame| [frame as f32; FEATURE_WIDTH]).collect();
            let recovered: Vec<_> = feature_windows(&frames)
                .into_iter()
                .flat_map(|window| {
                    (window.keep_from..window.keep_to).map(move |frame| window.values[frame * FEATURE_WIDTH] as usize)
                })
                .collect();
            assert_eq!(recovered, (0..count).collect::<Vec<_>>());
        }
    }

    #[test]
    fn alignment_tracks_utf16_word_offsets() {
        let vocab = HashMap::from([("|".to_string(), 1), ("а".to_string(), 2), ("б".to_string(), 3)]);
        let labels = [1, 2, 1, 3, 1];
        let mut logits = vec![-10.0; labels.len() * LOGITS_WIDTH];
        for (frame, label) in labels.into_iter().enumerate() {
            logits[frame * LOGITS_WIDTH + label] = 0.0;
        }
        let lines = ["🎵 а б".to_string(), "♪".to_string()];
        let result = align_lines(&logits, labels.len(), &lines, &vocab).unwrap();
        assert_eq!(result.word_start_utf16, vec![vec![3, 5], vec![]]);
        assert_eq!(result.word_times_ms, vec![vec![20, 60], vec![]]);
        assert_eq!(result.line_times_ms, vec![20, 20]);
        assert!(align_lines(&logits, labels.len(), &lines[1..], &vocab).is_err());
    }
}
