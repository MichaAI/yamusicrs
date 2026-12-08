use yamusic_core::tdt::{self, AlignmentScores, PhraseBias, TrackPhrases};

const BLANK: u32 = 8192;
const VOCAB: usize = BLANK as usize + 1;
const DURATIONS: usize = 5;

#[derive(uniffi::Record)]
pub struct UltraPhrases {
    pub title: Vec<u32>,
    pub artists: Vec<Vec<u32>>,
    pub album: Vec<u32>,
    pub genre: Vec<u32>,
    pub fragments: Vec<Vec<u32>>,
    pub choruses: Vec<Vec<u32>>,
}

#[derive(uniffi::Record)]
pub struct UltraToken {
    pub id: u32,
    pub start_frame: u32,
    pub end_frame: u32,
}

impl From<tdt::TimedToken> for UltraToken {
    fn from(token: tdt::TimedToken) -> Self {
        Self {
            id: token.id,
            start_frame: token.start_frame as u32,
            end_frame: token.end_frame as u32,
        }
    }
}

#[uniffi::export(with_foreign)]
pub trait UltraJoint: Send + Sync {
    fn recognition_logits(&self, frame: u32, prefix: u32, last_token: Option<u32>) -> Vec<u8>;
    fn alignment_scores(&self, frame: u32, prefix: u32, next: Option<u32>) -> Vec<f32>;
}

#[uniffi::export]
pub fn ultra_recognize(frames: u32, phrases: UltraPhrases, decoder: std::sync::Arc<dyn UltraJoint>) -> Vec<UltraToken> {
    let bias = PhraseBias::from_track(TrackPhrases {
        title: &phrases.title,
        artists: &phrases.artists,
        album: &phrases.album,
        genre: &phrases.genre,
        known_fragments: &phrases.fragments,
        recognized_choruses: &phrases.choruses,
    });
    let tokens = tdt::recognize(
        frames as usize,
        VOCAB,
        BLANK,
        &bias,
        |frame, history, tokens, durations| {
            let row = decoder.recognition_logits(frame as u32, history.len() as u32, history.last().map(|t| t.id));
            if row.len() != (VOCAB + DURATIONS) * 4 {
                return None;
            }
            for (score, bytes) in tokens.iter_mut().chain(durations).zip(row.as_chunks::<4>().0) {
                *score = f32::from_le_bytes(*bytes);
            }
            Some(())
        },
    );
    tokens.unwrap_or_default().into_iter().map(UltraToken::from).collect()
}

#[uniffi::export]
pub fn ultra_align(
    frames: u32,
    tokens: Vec<u32>,
    decoder: std::sync::Arc<dyn UltraJoint>,
) -> Vec<UltraToken> {
    let started = std::time::Instant::now();
    let mut joint_calls = 0;
    let result = tdt::align_beam(frames as usize, &tokens, BLANK, |frame, prefix, next| {
        joint_calls += 1;
        let row = decoder.alignment_scores(frame as u32, prefix as u32, next);
        let [blank, token, d0, d1, d2, d3, d4] = *row.as_slice() else {
            return None;
        };
        Some(AlignmentScores {
            blank,
            token,
            durations: [d0, d1, d2, d3, d4],
        })
    });
    tracing::info!(
        frames,
        tokens = tokens.len(),
        joint_calls,
        elapsed_ms = started.elapsed().as_millis() as u64,
        completed = result.is_some(),
        "Parakeet Ultra forced alignment"
    );
    result
        .map(|a| a.tokens.into_iter().map(UltraToken::from).collect())
        .unwrap_or_default()
}
