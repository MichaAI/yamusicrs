//! Мост ядра yamusicrs в Android: UniFFI-объект [`Core`].
//!
//! Движок живёт в своём потоке с рантаймом tokio. Kotlin шлёт команды методами `Core`,
//! а состояние получает колбэками [`CoreListener`]: снимок плеера (не чаще ~4 раз в секунду,
//! если меняется только позиция), список «Мне нравится», очередь и тосты.

use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use yamusic_core::api::{self, Track};
use yamusic_core::config::{Config, Paths};
use yamusic_core::engine::{self, Effect, Engine, Loadable, MY_WAVE, Screen};
use yamusic_core::protocol::{Protocol, lan};

pub use pages::{AlbumItem, ArtistItem, Page, PlaylistItem, Source};
use pages::{Pages, Reply, Req};

#[cfg(target_os = "android")]
mod aaudio;
#[cfg(target_os = "android")]
mod logcat;
mod pages;

uniffi::setup_scaffolding!();

#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct TrackItem {
    pub id: String,
    /// Название без версии.
    pub title: String,
    /// Версия («Remix», «Live», «feat. …») — то, что Яндекс пишет в скобках; пусто, если нет.
    pub version: String,
    pub artists: String,
    pub album: String,
    /// Обложка 400×400 (https), если есть.
    pub cover: Option<String>,
    /// Миниатюра 200×200 для списков.
    pub thumb: Option<String>,
    pub duration_ms: u64,
    pub available: bool,
    /// Для перехода к альбому и исполнителю (первому с id).
    pub album_id: Option<String>,
    pub artist_id: Option<String>,
    /// Все исполнители с id — переход к любому из них.
    pub artist_list: Vec<ArtistItem>,
    pub explicit: bool,
}

impl From<&Track> for TrackItem {
    fn from(t: &Track) -> Self {
        Self {
            id: t.id.clone(),
            title: t.title.clone(),
            version: t.version.clone().unwrap_or_default(),
            artists: t.artist_names(),
            album: t.album().map(|a| a.full_title()).unwrap_or_default(),
            cover: t.cover_uri().map(|u| api::cover_url(u, 400)),
            thumb: t.cover_uri().map(|u| api::cover_url(u, 200)),
            duration_ms: t.duration_ms.unwrap_or(0),
            available: t.available,
            album_id: t.album().map(|a| a.id.clone()).filter(|a| !a.is_empty()),
            artist_id: t.artists.iter().map(|a| a.id.clone()).find(|a| !a.is_empty()),
            artist_list: t
                .artists
                .iter()
                .filter(|a| !a.id.is_empty())
                .map(|a| ArtistItem {
                    id: a.id.clone(),
                    name: a.name.clone(),
                    photo: a.cover_uri().map(|u| api::cover_url(u, 200)),
                })
                .collect(),
            explicit: t.explicit(),
        }
    }
}

impl From<&lan::Track> for TrackItem {
    fn from(t: &lan::Track) -> Self {
        Self {
            id: t.id.clone(), title: t.title.clone(), artists: t.artists.clone(),
            version: String::new(),
            album: t.album.as_ref().map(|a| a.title.clone()).unwrap_or_default(),
            cover: t.cover.as_deref().map(|uri| api::cover_url(uri, 400)),
            thumb: t.cover.as_deref().map(|uri| api::cover_url(uri, 200)),
            duration_ms: t.duration_ms, available: true,
            album_id: t.album.as_ref().filter(|a| !a.id.is_empty()).map(|a| a.id.clone()),
            artist_id: None, artist_list: Vec::new(), explicit: false,
        }
    }
}

/// Исполнитель играющего трека для главного экрана: его фото.
#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct ArtistCard {
    pub artist_id: String,
    pub name: String,
    pub photo: Option<String>,
    /// Вырезанное фото с прозрачным фоном (PNG до 1000 px, пропорции как в оригинале); есть не у всех.
    pub cutout: Option<String>,
}

/// Пресет «колеса» Моей волны.
#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct WavePreset {
    pub name: String,
    pub description: Option<String>,
    /// Иконка агента (https, 200×200).
    pub icon: Option<String>,
    /// Цвет агента 0xRRGGBB.
    pub color: Option<u32>,
    pub seeds: Vec<String>,
    /// Это обычная Моя волна (в «колесе» она зовётся «Назад к привычному»).
    pub home: bool,
}

#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct LyricLine {
    /// Начало строки, мс (для обычного текста — 0).
    pub time_ms: u64,
    pub text: String,
}

#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct LyricsData {
    pub synced: bool,
    pub lines: Vec<LyricLine>,
}

#[derive(uniffi::Enum, Clone, PartialEq, Debug)]
pub enum Phase {
    /// Подключение; `error` — последняя ошибка сети, идут повторы.
    Connecting { error: Option<String> },
    /// Вход: код для ya.ru/device или вставка токена.
    Login {
        code: Option<String>,
        url: Option<String>,
        status: String,
        error: Option<String>,
    },
    Main,
}

/// Устройство аккаунта в Ynison («Слушать на…»), кроме нас.
#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct DeviceItem {
    pub id: String,
    pub title: String,
    /// `ANDROID`, `IOS`, `WEB`, `SMART_SPEAKER`…
    pub kind: String,
    pub active: bool,
    pub can_play: bool,
}

/// Что играет на другом устройстве (мы — пульт).
#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct RemoteNow {
    pub device: String,
    pub title: String,
    pub cover: Option<String>,
    pub paused: bool,
    /// Позиция на момент последнего ответа хаба; дальше тикает сама, если не на паузе.
    pub position_ms: u64,
    pub duration_ms: u64,
    pub has_prev: bool,
    pub has_next: bool,
}

#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct SharedOutput {
    pub id: String,
    pub name: String,
    pub has_next: bool,
    pub has_previous: bool,
}

#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct PlayerState {
    pub phase: Phase,
    /// Нет сети: играет только скачанное.
    pub offline: bool,
    /// Что звучит (или открывается, если `loading`).
    pub track: Option<TrackItem>,
    pub loading: bool,
    pub paused: bool,
    pub position_ms: u64,
    /// Экземпляр локального воспроизведения, в том числе при повторе того же трека.
    pub playback_token: Option<u64>,
    pub liked: bool,
    /// «FLAC 24/96», «AAC 256»… — пусто, пока не играет.
    pub format: String,
    pub queue_title: String,
    pub queue_pos: Option<u32>,
    pub queue_len: u32,
    pub wave: bool,
    /// Сиды и название играющей волны (пусто — играет не волна).
    pub wave_seeds: Vec<String>,
    pub wave_name: String,
    /// Волна запускается.
    pub wave_loading: bool,
    pub likes_loading: bool,
    /// Повтор трека и перемешивание следующих списков.
    pub repeat_one: bool,
    pub shuffle: bool,
    /// Ynison: другие устройства и что играет на активном из них.
    pub devices: Vec<DeviceItem>,
    pub remote: Option<RemoteNow>,
    pub lan_output: Option<SharedOutput>,
}

#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct ProtocolData {
    pub id: String,
    pub title: String,
    pub enabled: bool,
    pub status: String,
}

#[derive(uniffi::Record)]
pub struct BitPerfectGuide {
    pub output: String,
    pub sections: Vec<BitPerfectSection>,
}

#[derive(uniffi::Record)]
pub struct BitPerfectSection {
    pub title: String,
    pub description: String,
    pub entries: Vec<BitPerfectEntry>,
}

#[derive(uniffi::Record)]
pub struct BitPerfectEntry {
    pub title: String,
    pub description: String,
}

#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct LanDeviceData {
    pub id: String,
    pub name: String,
    pub fingerprint: String,
    pub trusted: bool,
    pub paired: bool,
    pub online: bool,
}

/// Настройки звука и отчётов (как вкладка «Настройки» в TUI).
#[derive(uniffi::Record, Clone, PartialEq, Debug)]
pub struct SettingsData {
    /// `lossless`, `hq` или `nq`.
    pub quality: String,
    pub normalize: bool,
    /// Целевая громкость выравнивания, LUFS.
    pub target_lufs: f32,
    /// Плавный переход, с (0 — встык).
    pub crossfade_secs: f32,
    pub report_plays: bool,
    /// Быстрый старт: из сети сначала AAC, lossless подменяет на ходу; следующие треки прогреваются.
    pub fast_start: bool,
    /// Список доиграл — дальше волна по нему.
    pub wave_after_list: bool,
    pub protocols: Vec<ProtocolData>,
    pub lan_fingerprint: Option<String>,
    pub lan_devices: Vec<LanDeviceData>,
    /// Офлайн-режим по своей воле: только скачанное.
    pub offline_mode: bool,
    /// Полная дата выхода альбома в его шапке.
    pub full_release_date: bool,
    /// «Похожее» под альбомом.
    pub album_similar: bool,
    /// Умное скачивание треков для офлайн-волны.
    pub smart_download: bool,
    /// Его качество: `lossless`, `hq` или `nq`.
    pub smart_quality: String,
    /// Сколько места ему отдать, ГиБ.
    pub smart_limit_gb: f32,
    /// Сколько уже занято умным скачиванием, ГиБ.
    pub smart_used_gb: f32,
    /// Окно докачки по местному времени, часы [с, до); равные — круглые сутки.
    pub smart_from_hour: u8,
    pub smart_to_hour: u8,
    /// Докачивать только не по мобильной сети.
    pub smart_wifi_only: bool,
    /// Эквалайзер: включён ли, усиления полос в дБ (число полос = длина списка).
    pub eq_enabled: bool,
    pub eq_gains: Vec<f32>,
    /// `blob`, `spectrum` или `both` (блоб + спектр).
    pub visualizer: String,
    pub spectrum_bars: u8,
    pub spectrum_smoothing: u8,
    pub spectrum_autosens: bool,
    /// Наплыв при ручной смене трека, с (0 — резко).
    pub switch_fade_secs: f32,
    /// Сохранять всё сыгранное (иначе — только коллекцию, остальное в кеш).
    pub keep_played: bool,
    /// Кеш сыгранного не из коллекции: сколько занято и лимит, ГиБ.
    pub cache_used_gb: f32,
    pub cache_limit_gb: f32,
    /// Вся библиотека: треков и ГиБ (с точностью 0,1).
    pub library_tracks: u32,
    pub library_gb: f32,
    /// Недавние поисковые запросы, свежие первыми.
    pub search_history: Vec<String>,
}

/// Кнопка в тосте.
#[derive(uniffi::Enum, Clone, Copy, PartialEq, Debug)]
pub enum ToastAction {
    /// «Играть» — продолжить восстановленную сессию.
    Resume,
    /// «Bit-perfect» — перезапустить ресемплящийся трек в родном формате.
    BitPerfect,
}

impl From<engine::ToastAction> for ToastAction {
    fn from(a: engine::ToastAction) -> Self {
        match a {
            engine::ToastAction::Resume => Self::Resume,
            engine::ToastAction::RestartBitPerfect => Self::BitPerfect,
        }
    }
}

#[uniffi::export(with_foreign)]
pub trait CoreListener: Send + Sync {
    fn on_state(&self, state: PlayerState);
    fn on_likes(&self, likes: Vec<TrackItem>);
    fn on_queue(&self, title: String, items: Vec<TrackItem>);
    /// `action` — кнопка в тосте; нажатие → `Core::toast_action`.
    fn on_toast(&self, text: String, error: bool, action: Option<ToastAction>);
    fn on_wheel(&self, presets: Vec<WavePreset>);
    /// Текст играющего трека `track_id`; `None` — текста нет.
    fn on_lyrics(&self, track_id: String, lyrics: Option<LyricsData>);
    /// Ответ на `open_*`, `search`, `releases`, `chart` — по id, который они вернули.
    fn on_page(&self, id: u64, page: Page);
    /// Свои плейлисты и «Настроили для вас».
    fn on_playlists(&self, own: Vec<PlaylistItem>, personal: Vec<PlaylistItem>);
    fn on_settings(&self, settings: SettingsData);
    /// Карточка исполнителя играющего трека (приходит после `on_state` с этим треком).
    fn on_artist(&self, card: ArtistCard);
    /// Фото исполнителя по запросу `request_artist_photos`; `None` — фото нет.
    fn on_artist_photo(&self, id: String, photo: Option<String>);
    /// id всех скачанных треков — при каждом изменении библиотеки.
    fn on_downloaded(&self, ids: Vec<String>);
    /// Трек экспортирован во временный файл `path`: перенести в общую «Музыку» под именем `name`.
    fn on_exported(&self, path: String, name: String);
}

enum Cmd {
    PlayPause,
    Play,
    Pause,
    BitPerfect,
    Next,
    Prev,
    PrevTrack,
    Seek(u64),
    SeekCurrent(String, Option<u64>, Option<String>, u64),
    PlayLikes(u32),
    PlayQueue(u32),
    SwitchQueue(u32),
    ToggleLike,
    Dislike,
    Wave,
    WaveSeeds(Vec<String>, String),
    SubmitToken(String),
    NewCode,
    Open(u64, Req),
    ClosePage(u64),
    PlayFrom(Source, u32),
    EnqueueFrom(Source, u32, bool),
    LikeFrom(Source, u32),
    DownloadFrom(Source),
    RedownloadModel,
    Quality(String),
    Normalize(bool),
    TargetLufs(f32),
    Crossfade(f32),
    EqEnabled(bool),
    EqBands(u32),
    EqGain(u32, f32),
    EqReset,
    Visualizer(String),
    SpectrumBars(u8),
    SpectrumSmoothing(u8),
    SpectrumAutosens(bool),
    ReportPlays(bool),
    FastStart(bool),
    WaveAfterList(bool),
    OfflineMode(bool),
    FullReleaseDate(bool),
    AlbumSimilar(bool),
    SmartDownload(bool),
    SmartQuality(String),
    SmartLimit(f32),
    SmartWindow(u8, u8),
    SmartWifiOnly(bool),
    ArtistPhotos(Vec<String>),
    /// Стереть скачанное; `true` — только подобранное для офлайн-волны.
    ClearDownloads(bool),
    Protocol(Protocol, bool),
    LanTrust(String, bool),
    LanOutput(Option<String>),
    Transfer(String),
    RemotePlayPause,
    RemoteSkip(i64),
    RemoteSeek(u64),
    ForgetSearch(String),
    SwitchFade(f32),
    KeepPlayed(bool),
    CacheLimit(f32),
    ClearCache,
    Refresh,
    RepeatOne(bool),
    Shuffle(bool),
    /// Трек источника — в свой плейлист `kind` («название» — для сообщения).
    AddToPlaylist(Source, u32, String, String),
    /// Новый плейлист с этим треком.
    NewPlaylist(Source, u32, String),
    ArtistLike(String, String, bool),
    AlbumLike(String, String, bool),
    /// Трейлер: (`artists`/`albums`, id, название).
    Trailer(String, String, String),
    /// Вернуть трек источника в рекомендации.
    Undislike(Source, u32),
    /// Пресейв будущего релиза (id, название, вкл).
    Presave(String, String, bool),
    /// Экспорт трека источника в формате (`flac`, `mp3`, `aac`, `small`, `wav`).
    Export(Source, u32, String),
    Shutdown,
}

#[derive(uniffi::Object)]
pub struct Core {
    tx: UnboundedSender<Cmd>,
    next_page: AtomicU64,
}

#[uniffi::export]
impl Core {
    /// `files_dir` — токен, состояние, снимок; `cache_dir` — обложки и временные файлы;
    /// `music_dir` — скачанные треки.
    #[uniffi::constructor]
    /// `device_name` — модель телефона, для списка «Слушать на…» в Ynison.
    pub fn new(
        files_dir: String,
        cache_dir: String,
        music_dir: String,
        device_name: String,
        listener: Arc<dyn CoreListener>,
    ) -> Arc<Self> {
        // Лог-файл рядом со скачанной музыкой: …/files/logs (adb читает без root).
        #[cfg(target_os = "android")]
        if let Some(files) = std::path::Path::new(&music_dir).parent() {
            logcat::open_file(&files.join("logs"));
        }
        init_logging();
        let (tx, rx) = unbounded_channel();
        let files = PathBuf::from(files_dir);
        let paths = Paths {
            config_file: files.join("config.toml"),
            token_file: files.join("token.json"),
            index_file: files.join("library.json"),
            state_file: files.join("state.json"),
            log_dir: files.join("logs"),
            cache_dir: PathBuf::from(cache_dir),
        };
        let music = PathBuf::from(music_dir);
        std::thread::Builder::new()
            .name("engine".into())
            .spawn(move || {
                let rt = tokio::runtime::Builder::new_multi_thread()
                    .enable_all()
                    .build()
                    .expect("tokio");
                rt.block_on(run(paths, music, device_name, rx, listener));
                // Фоновые задачи (загрузки, Ynison) не держат выход.
                rt.shutdown_timeout(Duration::from_millis(200));
            })
            .expect("engine thread");
        Arc::new(Self {
            tx,
            next_page: AtomicU64::new(1),
        })
    }

    pub fn play_pause(&self) {
        self.send(Cmd::PlayPause);
    }

    pub fn play(&self) {
        self.send(Cmd::Play);
    }

    pub fn pause(&self) {
        self.send(Cmd::Pause);
    }

    /// Нажата кнопка в тосте.
    pub fn toast_action(&self, action: ToastAction) {
        self.send(match action {
            ToastAction::Resume => Cmd::Play,
            ToastAction::BitPerfect => Cmd::BitPerfect,
        });
    }

    pub fn next(&self) {
        self.send(Cmd::Next);
    }

    pub fn prev(&self) {
        self.send(Cmd::Prev);
    }

    /// Предыдущий трек, даже если текущий играет дольше 4 с (свайп).
    pub fn prev_track(&self) {
        self.send(Cmd::PrevTrack);
    }

    pub fn seek(&self, position_ms: u64) {
        self.send(Cmd::Seek(position_ms));
    }

    pub fn seek_current(&self, track_id: String, token: Option<u64>, output_id: Option<String>, position_ms: u64) {
        self.send(Cmd::SeekCurrent(track_id, token, output_id, position_ms));
    }

    /// Играть «Мне нравится» с трека `index` (по порядку из `on_likes`).
    pub fn play_likes(&self, index: u32) {
        self.send(Cmd::PlayLikes(index));
    }

    /// Перейти к треку очереди `index` (по порядку из `on_queue`).
    pub fn play_queue(&self, index: u32) {
        self.send(Cmd::PlayQueue(index));
    }

    /// Листание очереди свайпом: на паузе остаётся на паузе (в отличие от `play_queue`).
    pub fn switch_queue(&self, index: u32) {
        self.send(Cmd::SwitchQueue(index));
    }

    /// Лайк или снять лайк.
    pub fn toggle_like(&self) {
        self.send(Cmd::ToggleLike);
    }

    /// «Не рекомендовать» играющий и сразу следующий.
    pub fn dislike(&self) {
        self.send(Cmd::Dislike);
    }

    /// Моя волна (без сети — офлайн-волна по скачанному).
    pub fn start_wave(&self) {
        self.send(Cmd::Wave);
    }

    /// Волна по сидам пресета (`on_wheel`).
    pub fn start_wave_with(&self, seeds: Vec<String>, name: String) {
        self.send(Cmd::WaveSeeds(seeds, name));
    }

    pub fn submit_token(&self, token: String) {
        self.send(Cmd::SubmitToken(token));
    }

    /// Новый код для входа (старый истёк).
    pub fn new_login_code(&self) {
        self.send(Cmd::NewCode);
    }

    /// Плейлист (свой, «Настроили для вас», найденный).
    pub fn open_playlist(&self, uid: String, kind: String) -> u64 {
        self.open(Req::Playlist { uid, kind })
    }

    pub fn open_album(&self, id: String) -> u64 {
        self.open(Req::Album(id, true))
    }

    pub fn open_artist(&self, id: String) -> u64 {
        self.open(Req::Artist(id))
    }

    /// «Похожие треки»; `title` — для заголовка страницы.
    pub fn open_similar(&self, track_id: String, title: String) -> u64 {
        self.open(Req::Similar { track_id, title })
    }

    /// Поиск; запрос запоминается в истории.
    pub fn search(&self, query: String) -> u64 {
        self.open(Req::Search(query))
    }

    /// Новые релизы (страница альбомов).
    pub fn releases(&self) -> u64 {
        self.open(Req::Releases)
    }

    pub fn chart(&self) -> u64 {
        self.open(Req::Chart)
    }

    /// Скачанное (работает и без сети).
    pub fn downloaded(&self) -> u64 {
        self.open(Req::Downloaded)
    }

    /// Страница закрыта — её треки больше не нужны.
    pub fn close_page(&self, id: u64) {
        self.send(Cmd::ClosePage(id));
    }

    /// Играть список `source` с трека `index` (очередь — перейти к треку).
    pub fn play_from(&self, source: Source, index: u32) {
        self.send(Cmd::PlayFrom(source, index));
    }

    /// В очередь: `next` — следующим, иначе в конец.
    pub fn enqueue_from(&self, source: Source, index: u32, next: bool) {
        self.send(Cmd::EnqueueFrom(source, index, next));
    }

    /// Перекачать модель офлайн-волны (настройки → офлайн).
    pub fn redownload_offline_model(&self) {
        self.send(Cmd::RedownloadModel);
    }

    /// Скачать все треки списка (плейлист, альбом, «Мне нравится») в библиотеку.
    pub fn download_from(&self, source: Source) {
        self.send(Cmd::DownloadFrom(source));
    }

    pub fn like_from(&self, source: Source, index: u32) {
        self.send(Cmd::LikeFrom(source, index));
    }

    /// `lossless`, `hq` или `nq`.
    pub fn set_quality(&self, quality: String) {
        self.send(Cmd::Quality(quality));
    }

    pub fn set_normalize(&self, on: bool) {
        self.send(Cmd::Normalize(on));
    }

    pub fn set_target_lufs(&self, lufs: f32) {
        self.send(Cmd::TargetLufs(lufs));
    }

    pub fn set_crossfade(&self, secs: f32) {
        self.send(Cmd::Crossfade(secs));
    }

    pub fn set_eq_enabled(&self, on: bool) {
        self.send(Cmd::EqEnabled(on));
    }

    /// Число полос эквалайзера (3..=31); усиления пересчитываются по кривой.
    pub fn set_eq_bands(&self, n: u32) {
        self.send(Cmd::EqBands(n));
    }

    pub fn set_eq_gain(&self, band: u32, db: f32) {
        self.send(Cmd::EqGain(band, db));
    }

    pub fn reset_eq(&self) {
        self.send(Cmd::EqReset);
    }

    /// Фон плеера: `blob`, `spectrum` или `both`.
    pub fn set_visualizer(&self, kind: String) {
        self.send(Cmd::Visualizer(kind));
    }

    pub fn bit_perfect_guide(&self) -> BitPerfectGuide {
        use yamusic_core::audio::bit_perfect::{ANDROID_OUTPUT, GUIDE, Impact};

        BitPerfectGuide {
            output: ANDROID_OUTPUT.into(),
            sections: Impact::ALL
                .into_iter()
                .map(|impact| BitPerfectSection {
                    title: impact.title().into(),
                    description: impact.description().into(),
                    entries: GUIDE
                        .iter()
                        .filter(|entry| entry.impact == impact)
                        .map(|entry| BitPerfectEntry {
                            title: entry.title.into(),
                            description: entry.description.into(),
                        })
                        .collect(),
                })
                .collect(),
        }
    }

    pub fn set_spectrum_bars(&self, bars: u8) {
        self.send(Cmd::SpectrumBars(bars));
    }

    pub fn set_spectrum_smoothing(&self, smoothing: u8) {
        self.send(Cmd::SpectrumSmoothing(smoothing));
    }

    pub fn set_spectrum_autosens(&self, enabled: bool) {
        self.send(Cmd::SpectrumAutosens(enabled));
    }

    /// Готовые уровни столбиков 0..1 для отрисовки.
    pub fn spectrum(&self) -> Vec<f32> {
        SHARED.get().map(|s| s.spectrum().levels().to_vec()).unwrap_or_default()
    }

    pub fn set_report_plays(&self, on: bool) {
        self.send(Cmd::ReportPlays(on));
    }

    pub fn set_fast_start(&self, on: bool) {
        self.send(Cmd::FastStart(on));
    }

    pub fn set_wave_after_list(&self, on: bool) {
        self.send(Cmd::WaveAfterList(on));
    }

    /// Сеть сменилась (для качества «Авто»): `wifi`, `mobile`, `other` или `none`;
    /// `estimated_kbps` — оценка канала от системы, −1 — нет.
    pub fn set_network(&self, kind: String, estimated_kbps: i32) {
        use std::sync::atomic::Ordering::Relaxed;
        let n = match kind.as_str() {
            "wifi" => 1,
            "mobile" => 2,
            "none" => 3,
            _ => 0,
        };
        api::NET.network.store(n, Relaxed);
        api::NET.estimated_kbps.store(estimated_kbps, Relaxed);
    }

    pub fn set_offline_mode(&self, on: bool) {
        self.send(Cmd::OfflineMode(on));
    }

    pub fn set_full_release_date(&self, on: bool) {
        self.send(Cmd::FullReleaseDate(on));
    }

    pub fn set_album_similar(&self, on: bool) {
        self.send(Cmd::AlbumSimilar(on));
    }

    pub fn set_smart_download(&self, on: bool) {
        self.send(Cmd::SmartDownload(on));
    }

    /// `lossless`, `hq` или `nq`.
    pub fn set_smart_quality(&self, q: String) {
        self.send(Cmd::SmartQuality(q));
    }

    pub fn set_smart_limit(&self, gb: f32) {
        self.send(Cmd::SmartLimit(gb));
    }

    /// Окно докачки, часы [с, до); равные — круглые сутки.
    pub fn set_smart_window(&self, from: u8, to: u8) {
        self.send(Cmd::SmartWindow(from, to));
    }

    /// Доспросить фото исполнителей (ответы придут в `on_artist_photo`).
    pub fn request_artist_photos(&self, ids: Vec<String>) {
        self.send(Cmd::ArtistPhotos(ids));
    }

    /// Стереть скачанное: всё или только подобранное для офлайн-волны.
    pub fn clear_downloads(&self, only_smart: bool) {
        self.send(Cmd::ClearDownloads(only_smart));
    }

    pub fn set_smart_wifi_only(&self, on: bool) {
        self.send(Cmd::SmartWifiOnly(on));
    }

    pub fn set_ynison(&self, on: bool) {
        self.send(Cmd::Protocol(Protocol::Ynison, on));
    }

    pub fn set_protocol(&self, id: String, on: bool) {
        if let Some(protocol) = Protocol::from_id(&id) {
            self.send(Cmd::Protocol(protocol, on));
        }
    }

    pub fn set_lan_trust(&self, id: String, trusted: bool) {
        self.send(Cmd::LanTrust(id, trusted));
    }

    pub fn select_lan_output(&self, id: Option<String>) {
        self.send(Cmd::LanOutput(id));
    }

    /// Перевести воспроизведение на устройство; пустая строка — сюда.
    pub fn transfer(&self, device_id: String) {
        self.send(Cmd::Transfer(device_id));
    }

    /// Пульт: пауза/игра на активном устройстве.
    pub fn remote_play_pause(&self) {
        self.send(Cmd::RemotePlayPause);
    }

    pub fn remote_next(&self) {
        self.send(Cmd::RemoteSkip(1));
    }

    pub fn remote_prev(&self) {
        self.send(Cmd::RemoteSkip(-1));
    }

    pub fn remote_seek(&self, position_ms: u64) {
        self.send(Cmd::RemoteSeek(position_ms));
    }

    pub fn forget_search(&self, query: String) {
        self.send(Cmd::ForgetSearch(query));
    }

    /// Наплыв при ручной смене трека, с (0 — резко).
    pub fn set_switch_fade(&self, secs: f32) {
        self.send(Cmd::SwitchFade(secs));
    }

    /// Сохранять всё сыгранное (`false` — только коллекцию, остальное — в кеш с лимитом).
    pub fn set_keep_played(&self, on: bool) {
        self.send(Cmd::KeepPlayed(on));
    }

    pub fn set_cache_limit(&self, gb: f32) {
        self.send(Cmd::CacheLimit(gb));
    }

    /// Стереть кеш сыгранного не из коллекции.
    pub fn clear_cache(&self) {
        self.send(Cmd::ClearCache);
    }

    /// Перечитать с сервера лайки, плейлисты, подборки и пресеты волны (потянули вниз).
    pub fn refresh(&self) {
        self.send(Cmd::Refresh);
    }

    pub fn set_repeat_one(&self, on: bool) {
        self.send(Cmd::RepeatOne(on));
    }

    /// Перемешивать списки при запуске (действует на следующий включённый список).
    pub fn set_shuffle(&self, on: bool) {
        self.send(Cmd::Shuffle(on));
    }

    /// Добавить трек источника в свой плейлист `kind` (в конец).
    pub fn add_to_playlist(&self, source: Source, index: u32, kind: String, title: String) {
        self.send(Cmd::AddToPlaylist(source, index, kind, title));
    }

    /// Создать плейлист `title` и положить в него трек источника.
    pub fn new_playlist_with(&self, source: Source, index: u32, title: String) {
        self.send(Cmd::NewPlaylist(source, index, title));
    }

    /// Исполнитель в коллекцию или из неё.
    pub fn set_artist_like(&self, id: String, name: String, on: bool) {
        self.send(Cmd::ArtistLike(id, name, on));
    }

    /// Альбом в коллекцию или из неё.
    pub fn set_album_like(&self, id: String, name: String, on: bool) {
        self.send(Cmd::AlbumLike(id, name, on));
    }

    /// Трейлер исполнителя (`artists`) или альбома (`albums`): фрагменты треков подряд.
    pub fn play_trailer(&self, kind: String, id: String, name: String) {
        self.send(Cmd::Trailer(kind, id, name));
    }

    /// «Об исполнителе» целиком (страница `Page::About`).
    pub fn about_artist(&self, id: String) -> u64 {
        self.open(Req::About(id))
    }

    /// Чужие плейлисты в коллекции (страница `Page::Playlists`).
    pub fn liked_playlists(&self) -> u64 {
        self.open(Req::LikedPlaylists)
    }

    /// Скрытые треки (страница `Page::Tracks` с `hidden`).
    pub fn disliked(&self) -> u64 {
        self.open(Req::Disliked)
    }

    /// Вернуть трек в рекомендации.
    pub fn undislike_from(&self, source: Source, index: u32) {
        self.send(Cmd::Undislike(source, index));
    }

    /// Пресейв: будущий релиз сам ляжет в коллекцию в день выхода.
    pub fn set_presave(&self, id: String, name: String, on: bool) {
        self.send(Cmd::Presave(id, name, on));
    }

    /// «Вы недавно слушали» — страница треков.
    pub fn history(&self) -> u64 {
        self.open(Req::History)
    }

    /// Альбомы в коллекции (страница `Page::Albums`).
    pub fn liked_albums(&self) -> u64 {
        self.open(Req::LikedAlbums)
    }

    /// Любимые исполнители (страница `Page::Artists`).
    pub fn liked_artists(&self) -> u64 {
        self.open(Req::LikedArtists)
    }

    /// Экспорт трека файлом: `flac`, `mp3`, `aac`, `small` (HE-AAC 64) или `wav`.
    /// Готовый файл придёт в `on_exported`.
    pub fn export_from(&self, source: Source, index: u32, format: String) {
        self.send(Cmd::Export(source, index, format));
    }

    /// Строка от Kotlin в общий лог (logcat + файл).
    pub fn log(&self, text: String) {
        tracing::info!("{text}");
    }

    /// Сохранить сессию и остановить звук (приложение закрывается).
    pub fn shutdown(&self) {
        self.send(Cmd::Shutdown);
    }
}

impl Core {
    fn send(&self, c: Cmd) {
        let _ = self.tx.send(c);
    }

    fn open(&self, req: Req) -> u64 {
        let id = self.next_page.fetch_add(1, Ordering::Relaxed);
        self.send(Cmd::Open(id, req));
        id
    }
}

fn init_logging() {
    // Паника в потоке движка иначе молча убивает его: stderr на Android никуда не идёт.
    std::panic::set_hook(Box::new(|info| {
        let thread = std::thread::current().name().unwrap_or("?").to_string();
        tracing::error!("паника в потоке {thread}: {info}");
    }));
    #[cfg(target_os = "android")]
    {
        let _ = tracing_subscriber::fmt()
            .with_env_filter(tracing_subscriber::EnvFilter::new("info,yamusic_core=debug,yamusic_android=debug"))
            .with_writer(logcat::Logcat)
            .with_ansi(false)
            .without_time()
            .try_init();
    }
}

#[cfg(target_os = "android")]
fn output() -> yamusic_core::audio::OutputFactory {
    Box::new(aaudio::spawn)
}

/// Вне Android вывода нет (крейт собирается на хосте только ради генерации привязок).
#[cfg(not(target_os = "android"))]
fn output() -> yamusic_core::audio::OutputFactory {
    Box::new(|_| Err(color_eyre::eyre::eyre!("yamusic-android работает только на Android")))
}

static SHARED: std::sync::OnceLock<Arc<yamusic_core::audio::Shared>> = std::sync::OnceLock::new();

async fn run(paths: Paths, music: PathBuf, device_name: String, mut rx: UnboundedReceiver<Cmd>, listener: Arc<dyn CoreListener>) {
    let mut cfg = Config::load(&paths);
    cfg.library_dir = music;
    // На телефоне Ynison — только по явному включению в настройках (рядом и так официальное
    // приложение, а лишние попытки при отказе сервера продлевают его go-away).
    cfg.ynison = ynison_flag(&paths).exists();
    // На телефоне место дорого: насовсем — только коллекция, остальное сыгранное — кеш.
    if cfg.keep_played.is_none() {
        cfg.keep_played = Some(false);
    }
    let export_dir = paths.cache_dir.join("export");
    let (etx, mut erx) = unbounded_channel();
    let mut engine = match Engine::new(etx, cfg, paths, false, output()) {
        Ok(e) => e,
        Err(e) => {
            tracing::error!("движок не запустился: {e:#}");
            listener.on_toast(format!("Движок не запустился: {e:#}"), true, None);
            return;
        }
    };
    let shared = engine.player.shared();
    let _ = SHARED.set(shared);
    engine.yn_kind = "ANDROID";
    engine.yn_title = Some(format!("yamusicrs · {device_name}"));
    engine.start_protocols();
    let mut publisher = Publisher::default();
    let mut pages = Pages::default();
    // Карточки исполнителей: один запрос на исполнителя за запуск.
    let mut artist_cache: std::collections::HashMap<String, std::sync::Arc<parking_lot::Mutex<Option<ArtistCard>>>> =
        std::collections::HashMap::new();
    let (ptx, mut prx) = unbounded_channel::<Reply>();
    loop {
        // Играет — такт 50 мс (позиция, переходы); на паузе и в тишине — раз в 400 мс: процессор
        // телефона не будится двадцать раз в секунду впустую. Команды и ответы сети приходят сразу.
        let idle = engine.player.paused() || (engine.now.is_none() && engine.loading_track.is_none());
        let tick = tokio::time::sleep(Duration::from_millis(if idle { 400 } else { 50 }));
        tokio::select! {
            c = rx.recv() => match c {
                None | Some(Cmd::Shutdown) => {
                    engine.shutdown();
                    return;
                }
                Some(Cmd::ArtistPhotos(ids)) => {
                    for id in ids {
                        let Some(c) = engine.client() else { break };
                        let l = listener.clone();
                        tokio::spawn(async move {
                            let photo = c.artist_photo(&id).await.ok().flatten().map(|u| api::cover_url(&u, 200));
                            l.on_artist_photo(id, photo);
                        });
                    }
                }
                Some(Cmd::Export(src, i, fmt)) => {
                    let t = source_tracks(&engine, &pages, &src).and_then(|(_, v)| v.get(i as usize).cloned());
                    if let (Some(t), Some(fmt)) = (t, yamusic_core::export::Format::parse(&fmt)) {
                        engine.export(t, fmt, export_dir.clone());
                    }
                }
                Some(c) => command(&mut engine, &mut pages, &ptx, c),
            },
            Some(m) = erx.recv() => engine.on_msg(m),
            Some((id, r)) = prx.recv() => {
                tracing::debug!("страница {id}: {}", if r.is_ok() { "готова" } else { "ошибка" });
                listener.on_page(id, pages.accept(&engine, id, r));
            }
            _ = tick => {}
        }
        engine.tick();
        for e in engine.take_effects() {
            match e {
                // Обычные сообщения («качество такое-то», «в очередь») на телефоне видны и так — в лог.
                Effect::Toast { text, error, action, notice } => {
                    if error || notice || action.is_some() {
                        listener.on_toast(text, error, action.map(Into::into));
                    } else {
                        tracing::debug!("{text}");
                    }
                }
                // Плейлисты изменились на сервере (создан, пополнен) — список обновится сам
                // (`on_playlists`), когда придёт ответ; здесь делать нечего.
                Effect::PlaylistOpFailed { .. } => {}
                Effect::LikesChanged => publisher.likes_dirty = true,
                Effect::Wheel { .. } => {
                    if let Loadable::Ready(items) = &engine.wave.items {
                        // Обычная Моя волна — первой: с неё начинают чаще всего.
                        let mut v: Vec<WavePreset> = items.iter().map(preset).collect();
                        v.sort_by_key(|p| !p.home);
                        listener.on_wheel(v);
                    }
                }
                Effect::Exported { path } => {
                    let name = path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
                    listener.on_exported(path.to_string_lossy().into_owned(), name);
                }
                Effect::TrackStarted { track, .. } => {
                    load_artist(&engine, &track, &mut artist_cache, listener.clone());
                    load_lyrics(&engine, track, listener.clone());
                }
                _ => {}
            }
        }
        publisher.publish(&engine, listener.as_ref());
    }
}

fn preset(i: &api::WheelItem) -> WavePreset {
    WavePreset {
        name: i.name().to_string(),
        description: i.data.wave.as_ref().and_then(|w| w.description.clone()),
        icon: i.icon().map(|u| api::cover_url(u, 200)),
        color: i.color().map(|(r, g, b)| (r as u32) << 16 | (g as u32) << 8 | b as u32),
        seeds: i.seeds(),
        home: i.seeds() == [MY_WAVE],
    }
}

/// Фото первого исполнителя трека — в фоне, с кешем по исполнителю.
fn load_artist(
    e: &Engine,
    t: &Track,
    cache: &mut std::collections::HashMap<String, Arc<parking_lot::Mutex<Option<ArtistCard>>>>,
    l: Arc<dyn CoreListener>,
) {
    let Some(a) = t.artists.iter().find(|a| !a.id.is_empty()) else { return };
    // Вырезка приходит в самом треке (в /artists/{id}/info её нет) — берём оттуда.
    // Размер с «m» вписывает в 1000×1000 без обрезки: «1000x1000» режет 1600×1280 до квадрата.
    let cutout = a.cutout_cover.as_ref().and_then(|c| c.uri.as_deref()).map(|u| api::cover_url(u, 1000).replacen("1000x1000", "m1000x1000", 1));
    if let Some(slot) = cache.get(&a.id) {
        let mut slot = slot.lock();
        if let Some(card) = slot.as_mut() {
            if card.cutout.is_none() {
                card.cutout = cutout;
            }
            l.on_artist(card.clone());
        }
        return;
    }
    let Some(c) = e.client() else { return };
    let slot = Arc::new(parking_lot::Mutex::new(None));
    cache.insert(a.id.clone(), slot.clone());
    let (id, name) = (a.id.clone(), a.name.clone());
    tokio::spawn(async move {
        let photo = match c.artist_photo(&id).await {
            Ok(p) => p,
            Err(err) => {
                tracing::debug!("фото исполнителя {id}: {err}");
                None
            }
        };
        let card = ArtistCard {
            artist_id: id,
            name,
            photo: photo.map(|u| api::cover_url(&u, 1000)),
            cutout,
        };
        *slot.lock() = Some(card.clone());
        l.on_artist(card);
    });
}

/// Текст зазвучавшего трека — в фоне; ответ уходит в Kotlin сам.
fn load_lyrics(e: &Engine, t: Track, l: Arc<dyn CoreListener>) {
    let (sync, text) = (t.has_sync_lyrics(), t.has_text_lyrics());
    if !sync && !text {
        return l.on_lyrics(t.id, None);
    }
    let (client, file) = (e.client.clone(), e.library.file(&t.id));
    tokio::spawn(async move {
        let (lyrics, _) = yamusic_core::lyrics::load(client, file, t.id.clone(), sync).await;
        let data = lyrics.map(|l| match l {
            yamusic_core::lyrics::Lyrics::Synced(v) => LyricsData {
                synced: true,
                lines: v
                    .into_iter()
                    .map(|x| LyricLine {
                        time_ms: (x.at * 1000.0) as u64,
                        text: x.text,
                    })
                    .collect(),
            },
            yamusic_core::lyrics::Lyrics::Plain(v) => LyricsData {
                synced: false,
                lines: v.into_iter().map(|text| LyricLine { time_ms: 0, text }).collect(),
            },
        });
        l.on_lyrics(t.id, data);
    });
}

/// Трек источника по индексу (с названием списка для очереди).
fn source_tracks<'a>(e: &'a Engine, p: &'a Pages, s: &Source) -> Option<(String, &'a [Track])> {
    match s {
        Source::Likes => e.likes.ready().map(|v| ("Мне нравится".to_string(), v.as_slice())),
        Source::Queue => Some((e.queue.title.clone(), e.queue.items.as_slice())),
        Source::Page { id } => p.tracks.get(id).map(|(t, v)| (t.clone(), v.as_slice())),
    }
}

/// Сиды волны, которой продолжится список, когда доиграет; пусто — по последнему треку.
fn seeds_of(e: &Engine, p: &Pages, s: &Source) -> Vec<String> {
    match s {
        // «Мне нравится» — плейлист 3 владельца.
        Source::Likes => e.client().map(|c| vec![format!("playlist:{}_3", c.uid)]).unwrap_or_default(),
        Source::Queue => e.queue.seeds.clone(),
        Source::Page { id } => p.seeds.get(id).cloned().into_iter().collect(),
    }
}

fn command(e: &mut Engine, pages: &mut Pages, ptx: &UnboundedSender<Reply>, c: Cmd) {
    let idle = e.now.is_none() && e.loading_track.is_none();
    match &c {
        Cmd::PlayPause | Cmd::Play | Cmd::Pause => tracing::debug!(
            "команда {}; idle={idle}, пауза={}",
            match &c { Cmd::PlayPause => "play/pause", Cmd::Play => "play", _ => "pause" },
            e.player.paused()
        ),
        _ => {}
    }
    match c {
        Cmd::PlayPause => e.toggle_pause(),
        Cmd::Play => e.set_playback_paused(false),
        Cmd::Pause => e.set_playback_paused(true),
        Cmd::BitPerfect => e.restart_bit_perfect(),
        Cmd::Next => e.next(),
        Cmd::Prev => e.prev(),
        Cmd::PrevTrack => e.prev_track(),
        Cmd::Seek(ms) => e.seek_to(ms as f64 / 1000.0),
        Cmd::SeekCurrent(track_id, token, output_id, ms) => {
            let current = if let Some((id, state)) = e.lan_active_device() {
                output_id.is_some_and(|output| output == id.to_string())
                    && state.track.as_ref().is_some_and(|track| track.id == track_id)
            } else {
                output_id.is_none()
                    && e.loading_track.is_none()
                    && e.now.as_ref().is_some_and(|n| Some(n.token) == token && n.track.id == track_id)
                    && e.player.position().is_some_and(|pos| Some(pos.token) == token)
            };
            if current {
                e.seek_to(ms as f64 / 1000.0);
            }
        }
        Cmd::PlayLikes(i) => {
            if let Loadable::Ready(v) = &e.likes {
                let v = v.clone();
                e.play_list(v, i as usize, "Мне нравится".into());
                e.queue.seeds = seeds_of(e, pages, &Source::Likes);
            }
        }
        Cmd::PlayQueue(i) => {
            if !e.lan_select_queue(i as usize, false) && (i as usize) < e.queue.items.len() {
                e.play_index(i as usize);
            }
        }
        Cmd::SwitchQueue(i) => {
            if !e.lan_select_queue(i as usize, true) && (i as usize) < e.queue.items.len() {
                e.switch_index(i as usize);
            }
        }
        Cmd::ToggleLike => e.toggle_playing_like(),
        Cmd::Dislike => e.dislike_current(),
        Cmd::Wave => {
            if e.offline {
                e.start_offline_wave();
            } else {
                e.start_wave(vec![MY_WAVE.into()], "Моя волна".into());
            }
        }
        Cmd::WaveSeeds(seeds, name) => e.start_wave(seeds, name),
        Cmd::SubmitToken(t) => {
            if let Some(input) = e.login_input() {
                *input = t;
                e.submit_pasted_token();
            }
        }
        Cmd::NewCode => e.begin_login(None),
        Cmd::Open(id, req) => {
            if let Req::Search(q) = &req {
                let q = q.trim().to_string();
                let h = &mut e.state.search_history;
                h.retain(|x| x.to_lowercase() != q.to_lowercase());
                h.insert(0, q);
                h.truncate(30);
                e.state.save(&e.paths);
            }
            tracing::debug!("открываю страницу {id}");
            let req = match req {
                Req::Album(a, _) => Req::Album(a, e.cfg.album_similar),
                r => r,
            };
            pages::open(e, id, req, ptx);
        }
        Cmd::ClosePage(id) => {
            pages.tracks.remove(&id);
            pages.seeds.remove(&id);
        }
        Cmd::PlayFrom(Source::Queue, i) => {
            if !e.lan_select_queue(i as usize, false) && (i as usize) < e.queue.items.len() {
                e.play_index(i as usize);
            }
        }
        Cmd::PlayFrom(s, i) => {
            if let Some((title, v)) = source_tracks(e, pages, &s) {
                let v = v.to_vec();
                e.play_list(v, i as usize, title);
                e.queue.seeds = seeds_of(e, pages, &s);
            }
        }
        Cmd::EnqueueFrom(s, i, next) => {
            if let Some(t) = source_tracks(e, pages, &s).and_then(|(_, v)| v.get(i as usize).cloned()) {
                e.enqueue(t, next);
            }
        }
        Cmd::RedownloadModel => e.redownload_offline_program(),
        Cmd::DownloadFrom(s) => {
            if let Some(v) = source_tracks(e, pages, &s).map(|(_, v)| v.to_vec()) {
                e.download_tracks(v);
            }
        }
        Cmd::LikeFrom(s, i) => {
            if let Some(t) = source_tracks(e, pages, &s).and_then(|(_, v)| v.get(i as usize).cloned()) {
                e.toggle_like(t);
            }
        }
        Cmd::Quality(q) => {
            let q = parse_quality(&q).unwrap_or(api::Quality::Lossless);
            if q != e.quality() {
                e.set_quality(q);
            }
        }
        Cmd::Normalize(on) => {
            if on != e.normalize() {
                e.toggle_normalize();
            }
        }
        Cmd::TargetLufs(v) => e.set_target_lufs(v),
        Cmd::Crossfade(v) => {
            if (v - e.crossfade()).abs() > 0.01 {
                e.set_crossfade(v);
            }
        }
        Cmd::EqEnabled(on) => {
            e.cfg.eq_enabled = on;
            e.apply_eq();
        }
        Cmd::EqBands(n) => {
            let n = (n as usize).clamp(3, 31);
            let old = e.cfg.eq_gains.clone();
            e.cfg.eq_gains = (0..n)
                .map(|i| {
                    if old.is_empty() {
                        return 0.0;
                    }
                    let t = if n == 1 { 0.0 } else { i as f32 / (n - 1) as f32 };
                    let x = t * (old.len() - 1) as f32;
                    let (a, b) = (x.floor() as usize, (x.ceil() as usize).min(old.len() - 1));
                    old[a] + (old[b] - old[a]) * (x - a as f32)
                })
                .collect();
            e.apply_eq();
        }
        Cmd::EqGain(i, db) => {
            if let Some(g) = e.cfg.eq_gains.get_mut(i as usize) {
                *g = db.clamp(-12.0, 12.0);
                e.apply_eq();
            }
        }
        Cmd::EqReset => {
            e.cfg.eq_gains.iter_mut().for_each(|g| *g = 0.0);
            e.apply_eq();
        }
        Cmd::Visualizer(k) => {
            e.cfg.visualizer = k;
            e.apply_spectrum();
        }
        Cmd::SpectrumBars(bars) => {
            e.cfg.spectrum.bars = bars;
            e.apply_spectrum();
        }
        Cmd::SpectrumSmoothing(smoothing) => {
            e.cfg.spectrum.smoothing = smoothing;
            e.apply_spectrum();
        }
        Cmd::SpectrumAutosens(enabled) => {
            e.cfg.spectrum.autosens = enabled;
            e.apply_spectrum();
        }
        Cmd::ReportPlays(on) => {
            if on != e.cfg.report_plays {
                e.toggle_report_plays();
            }
        }
        Cmd::FastStart(on) => {
            e.cfg.fast_start = on;
            e.cfg.save(&e.paths);
            if let Some(f) = &e.fetcher {
                f.set_fast_start(on);
            }
        }
        Cmd::WaveAfterList(on) => {
            e.cfg.wave_after_list = on;
            e.cfg.save(&e.paths);
        }
        Cmd::OfflineMode(on) => e.set_offline_mode(on),
        Cmd::FullReleaseDate(on) => {
            e.cfg.full_release_date = on;
            e.cfg.save(&e.paths);
        }
        Cmd::AlbumSimilar(on) => {
            e.cfg.album_similar = on;
            e.cfg.save(&e.paths);
        }
        Cmd::ClearDownloads(only_smart) => {
            e.library.clear(only_smart);
        }
        Cmd::SmartDownload(on) => e.set_smart_download(on),
        Cmd::SmartQuality(q) => {
            if let Some(q) = parse_quality(&q) {
                e.cfg.smart_quality = q;
                e.cfg.save(&e.paths);
            }
        }
        Cmd::SmartWindow(from, to) => {
            e.cfg.smart_from_hour = from % 24;
            e.cfg.smart_to_hour = to % 24;
            e.cfg.save(&e.paths);
        }
        Cmd::ArtistPhotos(_) => {}
        Cmd::SmartWifiOnly(on) => {
            e.cfg.smart_wifi_only = on;
            e.cfg.save(&e.paths);
        }
        Cmd::SmartLimit(gb) => {
            e.cfg.smart_limit_gb = gb.max(0.0) as f64;
            e.cfg.save(&e.paths);
        }
        Cmd::Protocol(protocol, on) => {
            if protocol == Protocol::Ynison {
                let flag = ynison_flag(&e.paths);
                let _ = if on {
                    std::fs::write(&flag, b"1")
                } else {
                    std::fs::remove_file(&flag)
                };
            }
            e.set_protocol(protocol, on);
        }
        Cmd::LanTrust(id, trusted) => e.set_lan_trust(&id, trusted),
        Cmd::LanOutput(id) => e.choose_lan_output(id.as_deref()),
        Cmd::Transfer(id) => {
            let id = if id.is_empty() {
                e.ynison.as_ref().map(|h| h.device_id.clone()).unwrap_or_default()
            } else {
                id
            };
            e.yn_transfer(&id);
        }
        Cmd::RemotePlayPause => e.yn_remote_toggle(),
        Cmd::RemoteSkip(d) => e.yn_remote_skip(d),
        Cmd::RemoteSeek(ms) => e.yn_remote_seek(ms),
        Cmd::ForgetSearch(q) => {
            e.state.search_history.retain(|h| h != &q);
            e.state.save(&e.paths);
        }
        Cmd::SwitchFade(secs) => e.set_switch_fade(secs),
        Cmd::KeepPlayed(on) => {
            if on != e.keep_played() {
                e.set_keep_played(on);
            }
        }
        Cmd::CacheLimit(gb) => {
            e.cfg.cache_gb = gb.max(0.0) as f64;
            e.library.set_stray_limit(e.cfg.cache_gb);
            e.cfg.save(&e.paths);
        }
        Cmd::ClearCache => {
            e.library.clear_stray();
        }
        Cmd::Refresh => e.refresh(),
        Cmd::RepeatOne(on) => e.set_repeat_one(on),
        Cmd::Shuffle(on) => e.set_shuffle(on),
        Cmd::AddToPlaylist(s, i, kind, title) => {
            if let Some(t) = source_tracks(e, pages, &s).and_then(|(_, v)| v.get(i as usize).cloned()) {
                e.pl_op(engine::PlOp::Append { kind, title, track: t.full_id() });
            }
        }
        Cmd::NewPlaylist(s, i, title) => {
            if let Some(t) = source_tracks(e, pages, &s).and_then(|(_, v)| v.get(i as usize).cloned()) {
                e.pl_op(engine::PlOp::Create { title, add: Some(t.full_id()) });
            }
        }
        Cmd::ArtistLike(id, name, on) => {
            if e.liked_artists.contains(&id) != on {
                e.toggle_entity(engine::Entity::ArtistLike, id, name);
            }
        }
        Cmd::AlbumLike(id, name, on) => {
            if e.liked_albums.contains(&id) != on {
                e.toggle_entity(engine::Entity::AlbumLike, id, name);
            }
        }
        Cmd::Trailer(kind, id, name) => e.play_trailer(if kind == "albums" { "albums" } else { "artists" }, id, name),
        Cmd::Undislike(s, i) => {
            if let Some(t) = source_tracks(e, pages, &s).and_then(|(_, v)| v.get(i as usize).cloned()) {
                e.undislike(t);
            }
        }
        Cmd::Presave(id, name, on) => e.set_entity(engine::Entity::Presave, id, name, on),
        Cmd::Export(..) => {}
        Cmd::Shutdown => {}
    }
}

/// Шлёт в Kotlin только изменившееся.
#[derive(Default)]
struct Publisher {
    last: Option<PlayerState>,
    last_at: Option<Instant>,
    likes_dirty: bool,
    likes_sent: bool,
    queue_mark: Option<(u64, u64, usize, usize)>,
    playlists_mark: Option<(usize, u64, usize)>,
    downloaded_mark: Option<usize>,
    settings: Option<SettingsData>,
    settings_at: Option<Instant>,
}

impl Publisher {
    fn publish(&mut self, e: &Engine, l: &dyn CoreListener) {
        let state = snapshot(e);
        // Позиция меняется каждый тик — её одну шлём не чаще 4 раз в секунду.
        let same_but_pos = self
            .last
            .as_ref()
            .is_some_and(|p| PlayerState { position_ms: state.position_ms, ..p.clone() } == state);
        let due = self.last_at.is_none_or(|t| t.elapsed() >= Duration::from_millis(250));
        if self.last.as_ref() != Some(&state) && (!same_but_pos || due) {
            l.on_state(state.clone());
            self.last = Some(state);
            self.last_at = Some(Instant::now());
        }
        if let Loadable::Ready(v) = &e.likes
            && (self.likes_dirty || !self.likes_sent)
        {
            l.on_likes(v.iter().map(TrackItem::from).collect());
            self.likes_dirty = false;
            self.likes_sent = true;
        }
        let remote = e.lan_active_device().map(|(_, state)| state);
        let mark = remote.map_or((0, e.queue.generation, 0, e.queue.items.len()), |state| {
            (state.claim, state.queue_id, state.queue_start, state.queue.len())
        });
        if self.queue_mark != Some(mark) {
            self.queue_mark = Some(mark);
            if let Some(remote) = remote {
                l.on_queue(remote.queue_title.clone(), remote.queue.iter().map(TrackItem::from).collect());
            } else {
                l.on_queue(e.queue.title.clone(), e.queue.items.iter().map(TrackItem::from).collect());
            }
        }
        let pls = match &e.playlists {
            Loadable::Ready(v) => v.as_slice(),
            _ => e.snapshot.playlists.as_slice(),
        };
        let mark = (
            // Свои плейлисты узнаются по uid — он известен только после входа.
            pls.len() + if e.client.is_some() { 1 << 24 } else { 0 },
            pls.iter().map(|p| p.revision as u64 + p.track_count.unwrap_or(0) as u64).sum(),
            e.personal.len(),
        );
        let dl = e.library.stats().0;
        if self.downloaded_mark != Some(dl) {
            self.downloaded_mark = Some(dl);
            l.on_downloaded(e.library.ids());
        }
        if self.playlists_mark != Some(mark) {
            self.playlists_mark = Some(mark);
            let (own, personal) = pages::playlists(e);
            l.on_playlists(own, personal);
        }
        // Настройки собираются с проходом по всей библиотеке (размеры) — не чаще пары раз в секунду.
        if self.settings.is_some() && self.settings_at.is_some_and(|t| t.elapsed() < Duration::from_millis(400)) {
            return;
        }
        self.settings_at = Some(Instant::now());
        let settings = SettingsData {
            quality: quality_str(e.quality()).into(),
            normalize: e.normalize(),
            target_lufs: e.cfg.normalize_target_lufs,
            crossfade_secs: e.crossfade(),
            report_plays: e.cfg.report_plays,
            fast_start: e.cfg.fast_start,
            wave_after_list: e.cfg.wave_after_list,
            protocols: Protocol::ALL
                .into_iter()
                .map(|protocol| ProtocolData {
                    id: protocol.id().into(),
                    title: protocol.title().into(),
                    enabled: e.protocol_enabled(protocol),
                    status: e.protocol_status(protocol),
                })
                .collect(),
            lan_fingerprint: e.lan_fingerprint(),
            lan_devices: if e.cfg.lan {
                e.lan_devices()
                    .into_iter()
                    .map(|device| LanDeviceData {
                        id: device.id,
                        name: device.name,
                        fingerprint: device.fingerprint,
                        trusted: device.trusted,
                        paired: device.paired,
                        online: device.online,
                    })
                    .collect()
            } else {
                Vec::new()
            },
            offline_mode: e.cfg.offline_mode,
            full_release_date: e.cfg.full_release_date,
            album_similar: e.cfg.album_similar,
            smart_download: e.cfg.smart_download,
            smart_quality: quality_str(e.cfg.smart_quality).into(),
            smart_limit_gb: e.cfg.smart_limit_gb as f32,
            // Округлено до 0,1 ГиБ: иначе настройки пересылаются на каждый скачанный мегабайт.
            smart_used_gb: gib(e.library.smart_bytes()),
            smart_from_hour: e.cfg.smart_from_hour,
            smart_to_hour: e.cfg.smart_to_hour,
            smart_wifi_only: e.cfg.smart_wifi_only,
            eq_enabled: e.cfg.eq_enabled,
            eq_gains: e.cfg.eq_gains.clone(),
            visualizer: e.cfg.visualizer.clone(),
            spectrum_bars: e.cfg.spectrum.bars,
            spectrum_smoothing: e.cfg.spectrum.smoothing,
            spectrum_autosens: e.cfg.spectrum.autosens,
            switch_fade_secs: e.cfg.switch_fade_secs,
            keep_played: e.keep_played(),
            cache_used_gb: gib(e.library.stray_bytes()),
            cache_limit_gb: e.cfg.cache_gb as f32,
            library_tracks: e.library.stats().0 as u32,
            library_gb: gib(e.library.stats().1),
            search_history: e.state.search_history.clone(),
        };
        if self.settings.as_ref() != Some(&settings) {
            l.on_settings(settings.clone());
            self.settings = Some(settings);
        }
    }
}

fn snapshot(e: &Engine) -> PlayerState {
    let phase = match &e.screen {
        Screen::Connecting(err) => Phase::Connecting { error: err.clone() },
        Screen::Login(l) => Phase::Login {
            code: l.code.as_ref().map(|c| c.user_code.clone()),
            url: l.code.as_ref().map(|c| c.verification_url.clone()),
            status: l.status.clone(),
            error: l.error.clone(),
        },
        Screen::Main => Phase::Main,
    };
    // Пока грузится выбранный, показываем уже его: `now` — ещё прежний, а позиция в очереди
    // новая, и экран на миг рассогласовывался (в карусели мелькала прошлая обложка).
    let track = e.loading_track.as_ref().or(e.now.as_ref().map(|n| &n.track));
    let now = e.now.as_ref().filter(|_| e.loading_track.is_none());
    let format = now.map_or_else(String::new, |n| {
        playback_format(&n.info.codec, n.info.rate, n.info.bits)
    });
    let shared_lan = e.lan_session_active();
    let mut state = PlayerState {
        phase,
        offline: e.offline,
        track: track.map(TrackItem::from),
        loading: e.loading_track.is_some(),
        paused: e.player.paused() || (e.now.is_none() && e.loading_track.is_none()),
        position_ms: now.map_or(0, |n| (n.pos * 1000.0) as u64),
        playback_token: now.map(|n| n.token),
        liked: track.is_some_and(|t| e.is_liked(t)),
        format,
        queue_title: e.queue.title.clone(),
        queue_pos: e.queue.pos.map(|p| p as u32),
        queue_len: e.queue.items.len() as u32,
        wave: matches!(e.queue.kind, engine::QueueKind::Wave { .. } | engine::QueueKind::OfflineWave),
        wave_seeds: match e.queue.kind {
            engine::QueueKind::Wave { .. } => e.wave.active_seeds.clone().unwrap_or_default(),
            _ => Vec::new(),
        },
        wave_name: e.wave.active_name.clone().unwrap_or_default(),
        wave_loading: e.wave.loading,
        likes_loading: matches!(e.likes, Loadable::Loading),
        repeat_one: e.repeat_one,
        shuffle: e.shuffle,
        devices: if shared_lan { Vec::new() } else { e
            .yn_devices()
            .into_iter()
            .map(|(id, title, kind, active, can_play)| DeviceItem { id, title, kind, active, can_play })
            .collect() },
        lan_output: None,
        remote: (!shared_lan).then(|| e.yn_remote()).flatten().and_then(|(device, q, st)| {
            let p = usize::try_from(q.index).ok().and_then(|i| q.items.get(i))?;
            Some(RemoteNow {
                device,
                title: p.title.clone(),
                cover: p.cover.as_deref().map(|u| api::cover_url(u, 400)),
                paused: st.paused,
                position_ms: st.progress_ms,
                duration_ms: st.duration_ms,
                has_prev: q.index > 0,
                has_next: (q.index as usize) + 1 < q.items.len(),
            })
        }),
    };
    if let Some((id, shared)) = e.lan_active_device() {
        state.track = shared.track.as_ref().map(TrackItem::from);
        state.loading = false;
        state.paused = shared.paused;
        state.position_ms = shared.position();
        state.playback_token = None;
        state.liked = shared.liked;
        state.format = playback_format(&shared.codec, shared.rate, shared.bits);
        state.queue_title = shared.queue_title.clone();
        state.queue_pos = shared.queue_index.and_then(|i| i.checked_sub(shared.queue_start)).and_then(|i| u32::try_from(i).ok());
        state.queue_len = shared.queue.len() as u32;
        state.wave = shared.wave;
        state.wave_seeds.clear();
        state.wave_name = if shared.wave { shared.queue_title.clone() } else { String::new() };
        state.wave_loading = false;
        state.repeat_one = shared.repeat;
        state.shuffle = shared.shuffle;
        state.remote = None;
        state.lan_output = Some(SharedOutput {
            id: id.to_string(),
            name: e.lan_remote().map_or_else(String::new, |(name, _)| name),
            has_next: shared.has_next,
            has_previous: shared.has_prev,
        });
    }
    state

}

fn ynison_flag(p: &Paths) -> PathBuf {
    p.token_file.with_file_name("ynison-on")
}

fn playback_format(codec: &str, rate: u32, bits: Option<u32>) -> String {
    if codec.is_empty() || rate == 0 {
        return String::new();
    }
    match bits {
        Some(bits) => format!("{codec} {bits}/{}", khz(rate)),
        None => format!("{codec} {}", khz(rate)),
    }
}

fn khz(rate: u32) -> String {
    if rate.is_multiple_of(1000) {
        format!("{}", rate / 1000)
    } else {
        format!("{:.1}", rate as f32 / 1000.0)
    }
}

fn quality_str(q: api::Quality) -> &'static str {
    q.as_str()
}

fn parse_quality(s: &str) -> Option<api::Quality> {
    Some(match s {
        "lossless" => api::Quality::Lossless,
        "hq" => api::Quality::Hq,
        "nq" => api::Quality::Nq,
        "auto" => api::Quality::Auto,
        _ => return None,
    })
}

/// Байты → ГиБ с точностью 0,1: иначе настройки пересылаются на каждый скачанный мегабайт.
fn gib(b: u64) -> f32 {
    (b as f64 / (1024.0 * 1024.0 * 1024.0) * 10.0).round() as f32 / 10.0
}
