//! Host-side search for Token-and-Duration Transducers. The runtime supplies the
//! joint network scores; frame indices refer to the unpadded encoder output.

use std::collections::{BTreeMap, VecDeque};
use std::rc::Rc;

const DURATIONS: usize = 5; // 0..=4 encoder frames for Parakeet TDT.
const MAX_ALIGNMENT_CELLS: usize = 2_000_000;
const MAX_TOKENS_PER_FRAME: usize = 10;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct TimedToken {
    pub id: u32,
    pub start_frame: usize,
    pub end_frame: usize,
}

#[derive(Debug, PartialEq, Eq)]
pub struct TimedWord {
    pub text: String,
    pub start_frame: usize,
    pub end_frame: usize,
}

/// Group SentencePiece tokens into words. The tokenizer should map control
/// tokens to an empty string and report an unknown ID with `None`.
pub fn words<'a>(tokens: &[TimedToken], mut piece: impl FnMut(u32) -> Option<&'a str>) -> Option<Vec<TimedWord>> {
    let mut result = Vec::new();
    let mut current: Option<TimedWord> = None;
    for token in tokens {
        for ch in piece(token.id)?.chars() {
            if ch == '▁' || ch.is_whitespace() {
                if let Some(word) = current.take() {
                    result.push(word);
                }
            } else {
                let word = current.get_or_insert_with(|| TimedWord {
                    text: String::new(),
                    start_frame: token.start_frame,
                    end_frame: token.end_frame,
                });
                word.text.push(ch);
                word.end_frame = word.end_frame.max(token.end_frame);
            }
        }
    }
    result.extend(current);
    Some(result)
}

#[derive(Default)]
pub struct TrackPhrases<'a> {
    pub title: &'a [u32],
    pub artists: &'a [Vec<u32>],
    pub album: &'a [u32],
    pub genre: &'a [u32],
    pub known_fragments: &'a [Vec<u32>],
    pub recognized_choruses: &'a [Vec<u32>],
}

#[derive(Default)]
struct PhraseNode {
    edges: BTreeMap<u32, usize>,
    failure: usize,
    boost: f32,
}

/// Aho–Corasick over pieces from the active model's tokenizer. Bias is bounded
/// per step, including when several phrases match or metadata is duplicated.
pub struct PhraseBias(Vec<PhraseNode>);

impl PhraseBias {
    pub fn from_track(track: TrackPhrases<'_>) -> Self {
        let mut nodes = vec![PhraseNode::default()];
        for (pieces, boost) in [(track.title, 0.8_f32), (track.album, 0.4), (track.genre, 0.2)]
            .into_iter()
            .chain(track.artists.iter().map(|phrase| (phrase.as_slice(), 0.8)))
            .chain(track.known_fragments.iter().map(|phrase| (phrase.as_slice(), 1.0)))
            .chain(track.recognized_choruses.iter().map(|phrase| (phrase.as_slice(), 0.5)))
        {
            let mut state = 0;
            for &id in pieces {
                let next = match nodes[state].edges.get(&id) {
                    Some(&next) => next,
                    None => {
                        let next = nodes.len();
                        nodes.push(PhraseNode::default());
                        nodes[state].edges.insert(id, next);
                        next
                    }
                };
                nodes[next].boost = nodes[next].boost.max(boost);
                state = next;
            }
        }

        let mut queue: VecDeque<_> = nodes[0].edges.values().copied().collect();
        while let Some(state) = queue.pop_front() {
            for (id, child) in nodes[state].edges.clone() {
                nodes[child].failure = transition(&nodes, nodes[state].failure, id);
                queue.push_back(child);
            }
        }
        Self(nodes)
    }

    fn best_token(&self, mut state: usize, blank: u32, logits: &[f32]) -> Option<u32> {
        let mut best = argmax(logits)?;
        let mut score = logits[best];
        loop {
            for (&id, &next) in &self.0[state].edges {
                if id == blank {
                    continue;
                }
                if let Some(&logit) = logits.get(id as usize).filter(|logit| logit.is_finite()) {
                    let biased = logit + self.0[next].boost;
                    if biased > score {
                        best = id as usize;
                        score = biased;
                    }
                }
            }
            if state == 0 {
                return u32::try_from(best).ok();
            }
            state = self.0[state].failure;
        }
    }
}

fn transition(nodes: &[PhraseNode], mut state: usize, id: u32) -> usize {
    loop {
        if let Some(&next) = nodes[state].edges.get(&id) {
            return next;
        }
        if state == 0 {
            return 0;
        }
        state = nodes[state].failure;
    }
}

fn argmax(values: &[f32]) -> Option<usize> {
    let (index, _) = values
        .iter()
        .copied()
        .enumerate()
        .filter(|&(_, value)| value.is_finite())
        .reduce(|best, item| if item.1 > best.1 { item } else { best })?;
    Some(index)
}

/// Greedy free recognition. Each call writes token logits and duration logits
/// separately. The predictor consumes the emitted history, skipping blank steps.
pub fn recognize(
    frames: usize,
    vocab_size: usize,
    blank: u32,
    bias: &PhraseBias,
    mut joint: impl FnMut(usize, &[TimedToken], &mut [f32], &mut [f32; DURATIONS]) -> Option<()>,
) -> Option<Vec<TimedToken>> {
    if blank as usize >= vocab_size {
        return None;
    }
    let mut tokens = Vec::new();
    let mut logits = vec![0.0; vocab_size];
    let mut durations = [0.0; DURATIONS];
    let mut state = 0;
    let mut frame: usize = 0;
    let mut zero_steps = 0;
    while frame < frames {
        joint(frame, &tokens, &mut logits, &mut durations)?;
        let id = bias.best_token(state, blank, &logits)?;
        let mut duration = argmax(&durations)?;
        if id == blank {
            duration = duration.max(1);
        } else {
            tokens.push(timed(id, frame, duration, frames));
            state = transition(&bias.0, state, id);
            zero_steps += 1;
            if zero_steps == MAX_TOKENS_PER_FRAME {
                duration = duration.max(1);
            }
        }
        if duration > 0 {
            frame = frame.saturating_add(duration);
            zero_steps = 0;
        }
    }
    Some(tokens)
}

#[derive(Clone, Copy)]
pub struct AlignmentScores {
    /// Log probability of blank, normalized over the full token vocabulary.
    pub blank: f32,
    /// Log probability of the next reference token, normalized over the same vocabulary.
    pub token: f32,
    /// Log probabilities normalized independently over the duration head.
    pub durations: [f32; DURATIONS],
}

pub struct Alignment {
    pub tokens: Vec<TimedToken>,
    pub log_probability: f32,
}

/// Viterbi alignment on the TDT lattice. The predictor state depends only on
/// the reference prefix, so the caller can evaluate and cache it once per prefix.
/// A blank advances time, a token advances the reference and may consume zero
/// frames. Long inputs must be split by the caller at reliable reference anchors.
pub fn align(
    frames: usize,
    reference: &[u32],
    blank: u32,
    mut joint: impl FnMut(usize, usize, Option<u32>) -> Option<AlignmentScores>,
) -> Option<Alignment> {
    align_banded(frames, reference, blank, |_, _| true, &mut joint)
}

pub fn align_banded(
    frames: usize,
    reference: &[u32],
    blank: u32,
    allows_token: impl Fn(usize, usize) -> bool,
    mut joint: impl FnMut(usize, usize, Option<u32>) -> Option<AlignmentScores>,
) -> Option<Alignment> {
    if frames == 0 || reference.is_empty() || reference.contains(&blank) {
        return None;
    }
    let width = reference.len().checked_add(1)?;
    let cells = frames.checked_add(1)?.checked_mul(width)?;
    if cells > MAX_ALIGNMENT_CELLS {
        return None;
    }

    let mut scores = vec![f32::NEG_INFINITY; cells];
    let mut previous = vec![u32::MAX; cells];
    scores[0] = 0.0;
    for frame in 0..frames {
        for prefix in 0..width {
            let from = frame * width + prefix;
            if !scores[from].is_finite() {
                continue;
            }
            let next = reference.get(prefix).copied().filter(|_| allows_token(frame, prefix));
            let step = joint(frame, prefix, next)?;
            for (emits, log_probability) in [(false, step.blank), (true, step.token)] {
                if (emits && next.is_none()) || !log_probability.is_finite() {
                    continue;
                }
                for duration in usize::from(!emits)..DURATIONS.min(frames - frame + 1) {
                    let to = (frame + duration) * width + prefix + usize::from(emits);
                    let score = scores[from] + log_probability + step.durations[duration];
                    if score.is_finite() && score > scores[to] {
                        scores[to] = score;
                        previous[to] = from as u32;
                    }
                }
            }
        }
    }

    let mut cursor = cells - 1;
    let log_probability = scores[cursor];
    if !log_probability.is_finite() {
        return None;
    }
    let mut tokens = Vec::with_capacity(reference.len());
    while cursor != 0 {
        let from = previous[cursor] as usize;
        let prefix = cursor % width;
        if prefix != from % width {
            let frame = from / width;
            tokens.push(timed(reference[prefix - 1], frame, cursor / width - frame, frames));
        }
        cursor = from;
    }
    tokens.reverse();
    Some(Alignment {
        tokens,
        log_probability,
    })
}

struct AlignmentStep {
    token: TimedToken,
    previous: Option<Rc<Self>>,
}

struct AlignmentPath {
    score: f32,
    last: Option<Rc<AlignmentStep>>,
    zero_steps: usize,
}

/// Align a fixed transcript across a long recording with a bounded beam per frame.
/// The callback scores only blank and the next reference token and receives global
/// frame and prefix indices, including across encoder windows.
pub fn align_beam(
    frames: usize,
    reference: &[u32],
    blank: u32,
    mut joint: impl FnMut(usize, usize, Option<u32>) -> Option<AlignmentScores>,
) -> Option<Alignment> {
    const BEAM: usize = 6;
    const SCORE_MARGIN: f32 = 4.0;
    // Keep progressing candidates competitive with paths that have emitted fewer
    // tokens. The bonus is used only for pruning, never for the final path score.
    const TOKEN_BONUS: f32 = 2.0;
    if frames == 0 || reference.is_empty() || reference.contains(&blank) {
        return None;
    }
    let rank = |prefix: usize, score: f32| score + prefix as f32 * TOKEN_BONUS;
    // Reserve one path that can finish even when the acoustically strongest
    // candidates stall on a low-scoring token. Other paths can lag or lead freely.
    let intro = frames / 8;
    let pace = |frame: usize| {
        reference.len().saturating_mul(frame.saturating_sub(intro)) / (frames - intro)
    };

    let mut pending: [BTreeMap<usize, AlignmentPath>; DURATIONS] = std::array::from_fn(|_| BTreeMap::new());
    pending[0].insert(0, AlignmentPath { score: 0.0, last: None, zero_steps: 0 });
    for frame in 0..frames {
        let paths = std::mem::take(&mut pending[frame % DURATIONS]);
        let mut ranked: Vec<_> = paths.into_iter().collect();
        ranked.sort_unstable_by(|(a, x), (b, y)| {
            rank(*b, y.score).total_cmp(&rank(*a, x.score)).then_with(|| a.cmp(b))
        });
        let Some((best_prefix, best)) = ranked.first() else {
            continue;
        };
        let cutoff = rank(*best_prefix, best.score) - SCORE_MARGIN;
        let current_target = pace(frame);
        let next_target = pace(frame + 1);
        let paced = ranked.iter().find(|(prefix, _)| *prefix >= current_target).map(|(prefix, _)| *prefix);
        let mut active = BTreeMap::new();
        for (prefix, path) in ranked {
            if Some(prefix) == paced || prefix == reference.len()
                || (active.len() < BEAM && rank(prefix, path.score) >= cutoff)
            {
                active.insert(prefix, path);
            }
        }
        let mut zero_budget = BEAM;
        // Prefix order lets a zero-duration token update the next state before it is scored.
        while let Some((prefix, path)) = active.pop_first() {
            let next = reference.get(prefix).copied();
            let step = joint(frame, prefix, next)?;
            for (id, log_probability) in std::iter::once((None, step.blank)).chain(next.map(|id| (Some(id), step.token))) {
                if !log_probability.is_finite() {
                    continue;
                }
                for duration in usize::from(id.is_none())..DURATIONS.min(frames - frame + 1) {
                    let score = path.score + log_probability + step.durations[duration];
                    if !score.is_finite() {
                        continue;
                    }
                    let next_prefix = prefix + usize::from(id.is_some());
                    let zero_steps = if duration == 0 { path.zero_steps + 1 } else { 0 };
                    let target = if duration == 0 {
                        let needed_for_pace = prefix >= current_target && prefix < next_target;
                        if zero_steps > MAX_TOKENS_PER_FRAME
                            || (zero_budget == 0 && !active.contains_key(&next_prefix))
                            || (!needed_for_pace && rank(next_prefix, score) < cutoff)
                        {
                            continue;
                        }
                        &mut active
                    } else {
                        &mut pending[(frame + duration) % DURATIONS]
                    };
                    if target.get(&next_prefix).is_some_and(|existing| existing.score >= score) {
                        continue;
                    }
                    let last = id.map_or_else(|| path.last.clone(), |id| {
                        Some(Rc::new(AlignmentStep {
                            token: timed(id, frame, duration, frames),
                            previous: path.last.clone(),
                        }))
                    });
                    if target.insert(next_prefix, AlignmentPath { score, last, zero_steps }).is_none() && duration == 0 {
                        zero_budget -= 1;
                    }
                }
            }
        }
    }
    let best = pending[frames % DURATIONS].remove(&reference.len())?;
    let mut tokens = Vec::with_capacity(reference.len());
    let mut cursor = best.last.as_deref();
    while let Some(step) = cursor {
        tokens.push(step.token);
        cursor = step.previous.as_deref();
    }
    tokens.reverse();
    Some(Alignment { tokens, log_probability: best.score })
}

fn timed(id: u32, start_frame: usize, duration: usize, frames: usize) -> TimedToken {
    TimedToken {
        id,
        start_frame,
        end_frame: start_frame.saturating_add(duration.max(1)).min(frames),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn beam_aligns_fixed_tokens_across_silence_and_encoder_windows() {
        let reference = [7, 9, 7, 21];
        let positions = [119, 124, 125, 229];
        let mut calls = 0;
        let alignment = align_beam(250, &reference, 0, |frame, prefix, next| {
            calls += 1;
            assert_eq!(next, reference.get(prefix).copied());
            let voiced = positions.get(prefix) == Some(&frame);
            Some(AlignmentScores {
                blank: if voiced { -5.0 } else { 0.0 },
                token: if voiced { 0.0 } else { -20.0 },
                durations: [0.0, 0.0, f32::NEG_INFINITY, f32::NEG_INFINITY, f32::NEG_INFINITY],
            })
        }).unwrap();
        assert_eq!(
            alignment.tokens.iter().map(|t| (t.id, t.start_frame)).collect::<Vec<_>>(),
            reference.into_iter().zip(positions).collect::<Vec<_>>(),
        );
        assert!(calls < 3 * 250, "unnecessary joint calls: {calls}");
    }

    #[test]
    fn beam_finishes_when_likely_blank_transitions_would_stall_search() {
        let reference: Vec<u32> = (1..=64).collect();
        let alignment = align_beam(250, &reference, 0, |_, _, _| {
            Some(AlignmentScores {
                blank: 0.0,
                token: -20.0,
                durations: [0.0, 0.0, f32::NEG_INFINITY, f32::NEG_INFINITY, f32::NEG_INFINITY],
            })
        }).unwrap();
        assert_eq!(alignment.tokens.iter().map(|t| t.id).collect::<Vec<_>>(), reference);
        assert!(alignment.tokens.last().unwrap().start_frame > 200);
    }

    #[test]
    fn beam_allows_zero_duration_subwords_in_the_same_frame() {
        let alignment = align_beam(3, &[7, 9, 11], 0, |frame, prefix, _| {
            Some(AlignmentScores {
                blank: 0.0,
                token: if frame == 1 { 0.0 } else { f32::NEG_INFINITY },
                durations: [
                    if prefix < 2 { 0.0 } else { f32::NEG_INFINITY },
                    0.0, f32::NEG_INFINITY, f32::NEG_INFINITY, f32::NEG_INFINITY,
                ],
            })
        }).unwrap();
        assert_eq!(
            alignment.tokens.iter().map(|t| t.start_frame).collect::<Vec<_>>(),
            [1, 1, 1],
        );
    }

    #[test]
    fn sentencepiece_words_keep_repeats_and_punctuation() {
        let vocabulary = ["▁не", "бо", "▁не", "бо", "!", ""];
        let tokens = [
            timed(0, 0, 1, 8),
            timed(1, 1, 1, 8),
            timed(2, 4, 1, 8),
            timed(3, 5, 1, 8),
            timed(4, 5, 0, 8),
            timed(5, 6, 1, 8),
        ];
        let words = words(&tokens, |id| vocabulary.get(id as usize).copied()).unwrap();
        assert_eq!(
            words[0],
            TimedWord {
                text: "небо".into(),
                start_frame: 0,
                end_frame: 2
            }
        );
        assert_eq!(
            words[1],
            TimedWord {
                text: "небо!".into(),
                start_frame: 4,
                end_frame: 6
            }
        );
        assert_eq!(words.len(), 2);
    }

    #[test]
    fn context_bias_follows_overlapping_phrases_and_restarts_at_root() {
        let bias = PhraseBias::from_track(TrackPhrases {
            title: &[1, 2, 1, 3],
            known_fragments: &[vec![2, 1, 4], vec![1, 2, 1, 3]],
            ..TrackPhrases::default()
        });
        let mut state = 0;
        for id in [1, 2, 1] {
            state = transition(&bias.0, state, id);
        }
        let logits = [0.0, -4.0, -4.0, -0.5, 0.1, 0.9];
        assert_eq!(bias.best_token(state, 5, &logits), Some(4));
        assert_eq!(bias.best_token(0, 5, &logits), Some(5));
        assert_eq!(transition(&bias.0, state, 5), 0);
    }

    #[test]
    fn each_metadata_source_can_bias_a_near_tie() {
        let bias = PhraseBias::from_track(TrackPhrases {
            title: &[1],
            artists: &[vec![2]],
            album: &[3],
            genre: &[4],
            known_fragments: &[vec![5]],
            recognized_choruses: &[vec![6]],
        });
        for id in 1..=6 {
            let mut logits = [-20.0; 7];
            logits[0] = 0.0;
            logits[id] = -0.1;
            assert_eq!(bias.best_token(0, 0, &logits), Some(id as u32));
            logits[0] = 2.0;
            assert_eq!(bias.best_token(0, 0, &logits), Some(0));
        }
    }

    #[test]
    fn recognition_handles_blank_zero_duration_and_repeated_pieces() {
        let bias = PhraseBias::from_track(TrackPhrases::default());
        let tokens = recognize(3, 2, 0, &bias, |frame, history, logits, durations| {
            *durations = [0.0, -1.0, -1.0, -1.0, -1.0];
            logits.copy_from_slice(if frame == 1 && history.len() < 2 {
                &[-1.0, 0.0]
            } else {
                &[0.0, -1.0]
            });
            Some(())
        })
        .unwrap();
        assert_eq!(tokens, vec![timed(1, 1, 0, 3), timed(1, 1, 0, 3)]);
    }

    #[test]
    fn constant_zero_duration_still_terminates() {
        let bias = PhraseBias::from_track(TrackPhrases::default());
        let tokens = recognize(2, 2, 0, &bias, |_, _, logits, durations| {
            logits.copy_from_slice(&[-1.0, 0.0]);
            *durations = [0.0, -1.0, -1.0, -1.0, -1.0];
            Some(())
        })
        .unwrap();
        assert_eq!(tokens.len(), 20);
        assert!(tokens.iter().all(|token| token.end_frame <= 2));
    }

    #[test]
    fn forced_alignment_preserves_zero_duration_tokens_and_the_last_frame() {
        let reference = [7, 7, 8];
        let aligned = align(5, &reference, 0, |frame, prefix, next| {
            assert_eq!(next, reference.get(prefix).copied());
            let mut durations = [f32::NEG_INFINITY; DURATIONS];
            let duration = match (frame, prefix) {
                (0, 0) => 3,
                (3, 0) => 0,
                (3, 1) | (4, 2) => 1,
                _ => return None,
            };
            durations[duration] = 0.0;
            Some(AlignmentScores {
                blank: if frame == 0 { 0.0 } else { f32::NEG_INFINITY },
                token: if frame == 0 { f32::NEG_INFINITY } else { -0.1 },
                durations,
            })
        })
        .unwrap();
        assert_eq!(
            aligned.tokens,
            [timed(7, 3, 0, 5), timed(7, 3, 1, 5), timed(8, 4, 1, 5)]
        );
        assert!((aligned.log_probability + 0.3).abs() < 1e-6);
    }

    #[test]
    fn forced_alignment_optimizes_global_path() {
        let aligned = align(3, &[2], 0, |frame, prefix, _| {
            Some(AlignmentScores {
                blank: if frame == 1 && prefix == 1 { -10.0 } else { -0.1 },
                token: [-0.05, -0.3, -1.0][frame],
                durations: [
                    f32::NEG_INFINITY,
                    0.0,
                    f32::NEG_INFINITY,
                    f32::NEG_INFINITY,
                    f32::NEG_INFINITY,
                ],
            })
        })
        .unwrap();
        assert_eq!(aligned.tokens, [timed(2, 1, 1, 3)]);
        assert!((aligned.log_probability + 0.5).abs() < 1e-6);
    }

    #[test]
    fn forced_alignment_rejects_bad_inputs_and_unreachable_paths() {
        let unreachable = |_, _, _| {
            Some(AlignmentScores {
                blank: f32::NEG_INFINITY,
                token: f32::NAN,
                durations: [0.0; DURATIONS],
            })
        };
        assert!(align(2, &[2], 0, unreachable).is_none());
        assert!(align(2, &[0], 0, |_, _, _| panic!()).is_none());
        assert!(align(0, &[2], 0, |_, _, _| panic!()).is_none());
        assert!(align(MAX_ALIGNMENT_CELLS, &[2], 0, |_, _, _| panic!()).is_none());
    }
}
