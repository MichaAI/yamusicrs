use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use tokio::sync::mpsc::{self, UnboundedReceiver};
use yamusic_core::api::Track;
use yamusic_core::audio::{Filler, Format, Output};
use yamusic_core::config::{Config, Paths};
use yamusic_core::engine::{Effect, Engine, Msg, QueueKind};
use yamusic_core::protocol::lan::Control;

struct OutputStub(Mutex<Option<Format>>);

impl Output for OutputStub {
    fn configure(&self, format: Format) {
        *self.0.lock().unwrap() = Some(format);
    }
    fn current(&self) -> Option<Format> {
        *self.0.lock().unwrap()
    }
    fn reconnect(&self) {}
    fn set_active(&self, _: bool) {}
    fn quit(&self) {}
}

struct Scratch(PathBuf);

impl Scratch {
    fn new() -> Self {
        let path = std::env::temp_dir().join(format!("yamusicrs-lan-{:016x}", rand::random::<u64>()));
        std::fs::create_dir(&path).unwrap();
        Self(path)
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

struct Player {
    engine: Engine,
    rx: UnboundedReceiver<Msg>,
    filler: Filler,
    track: Track,
}

impl Player {
    fn new(root: &Path, name: &str) -> Self {
        std::fs::create_dir(root).unwrap();
        let config = Config {
            lan: true,
            lan_port: 0,
            ynison: false,
            library_dir: root.to_owned(),
            ..Config::default()
        };
        let paths = Paths {
            config_file: root.join("config.toml"),
            token_file: root.join("token.json"),
            index_file: root.join("index.json"),
            state_file: root.join("state.json"),
            log_dir: root.join("log"),
            cache_dir: root.join("cache"),
        };
        std::fs::write(
            &paths.index_file,
            br#"{"tracks":{"42":{"path":"fixture.wav","codec":"pcm","size":240044,"last_played":0}}}"#,
        )
        .unwrap();
        let track: Track = serde_json::from_str(r#"{"id":"42","title":"Fixture","durationMs":15000}"#).unwrap();
        let (tx, rx) = mpsc::unbounded_channel();
        let output = Box::new(|_| Ok(Arc::new(OutputStub(Mutex::new(None))) as Arc<dyn Output>));
        let mut engine = Engine::new(tx, config, paths, true, output).unwrap();
        engine.yn_title = Some(name.to_owned());
        engine.start_protocols();
        let filler = engine.player.shared().filler(8000, 1);
        engine.replace_queue(vec![track.clone()], QueueKind::List, name.into());
        Self {
            engine,
            rx,
            filler,
            track,
        }
    }

    fn tick(&mut self) {
        while let Ok(msg) = self.rx.try_recv() {
            self.engine.on_msg(msg);
        }
        self.filler.fill(&mut [0.0; 160]);
        self.engine.tick();
    }
}

async fn wait(a: &mut Player, b: &mut Player, test: impl Fn(&mut Engine, &mut Engine) -> bool) {
    let deadline = Instant::now() + Duration::from_secs(14);
    loop {
        a.tick();
        b.tick();
        if test(&mut a.engine, &mut b.engine) {
            return;
        }
        if Instant::now() >= deadline {
            for p in [&mut *a, &mut *b] {
                eprintln!(
                    "{}: local {:?}, paused {}, remote {:?}",
                    p.engine.queue.title,
                    p.engine.now.as_ref().map(|n| (n.track.id.as_str(), n.pos)),
                    p.engine.player.paused(),
                    p.engine
                        .lan_remote()
                        .map(|(name, state)| (name, state.paused, state.position())),
                );
                for effect in p.engine.take_effects() {
                    if let Effect::Toast { text, .. } = effect {
                        eprintln!("{text}");
                    }
                }
            }
            panic!("shared playback condition timed out");
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
}

fn write_fixture(path: &Path) {
    // 15 seconds of mono 16-bit PCM at 8 kHz.
    let mut bytes = b"RIFF".to_vec();
    bytes.extend(240_036_u32.to_le_bytes());
    bytes.extend(b"WAVEfmt \x10\0\0\0\x01\0\x01\0");
    bytes.extend(8000_u32.to_le_bytes());
    bytes.extend(16000_u32.to_le_bytes());
    bytes.extend(b"\x02\0\x10\0data");
    bytes.extend(240_000_u32.to_le_bytes());
    bytes.resize(240_044, 0);
    std::fs::write(path, bytes).unwrap();
}

#[tokio::test]
#[ignore = "requires a multicast-capable IPv4 LAN interface"]
async fn follows_one_queue_and_moves_audio_between_paired_players() {
    let scratch = Scratch::new();
    let left = scratch.0.join("left");
    let right = scratch.0.join("right");
    let mut a = Player::new(&left, "LAN test left");
    let mut b = Player::new(&right, "LAN test right");
    write_fixture(&left.join("fixture.wav"));

    wait(&mut a, &mut b, |a, b| {
        a.lan_devices()
            .iter()
            .any(|d| d.fingerprint == b.lan_fingerprint().unwrap())
            && b.lan_devices()
                .iter()
                .any(|d| d.fingerprint == a.lan_fingerprint().unwrap())
    })
    .await;
    let af = a.engine.lan_fingerprint().unwrap();
    let bf = b.engine.lan_fingerprint().unwrap();
    let aid = b
        .engine
        .lan_devices()
        .into_iter()
        .find(|d| d.fingerprint == af)
        .unwrap()
        .id;
    let bid = a
        .engine
        .lan_devices()
        .into_iter()
        .find(|d| d.fingerprint == bf)
        .unwrap()
        .id;
    assert!(a.engine.lan_devices().iter().all(|d| !d.paired));
    a.engine.set_lan_trust(&bid, true);
    assert!(a.engine.lan_devices().iter().all(|d| !d.paired));
    assert!(!a.engine.lan_forward(Control::Toggle));
    b.engine.set_lan_trust(&aid, true);
    wait(&mut a, &mut b, |a, b| {
        a.lan_devices().iter().any(|d| d.id == bid && d.paired)
            && b.lan_devices().iter().any(|d| d.id == aid && d.paired)
    })
    .await;

    assert_eq!(
        Config::load(&a.engine.paths).lan_trusted.get(&bid).unwrap(),
        "LAN test right"
    );

    eprintln!("start local track");
    a.engine.play_index_at(0, 2.0, false);
    wait(&mut a, &mut b, |a, _| a.now.as_ref().is_some_and(|n| n.pos >= 2.0)).await;
    eprintln!("reject missing track");
    a.engine.take_effects();
    a.engine.choose_lan_output(Some(&bid));
    wait(&mut a, &mut b, |a, _| {
        a.take_effects().iter().any(
            |effect| matches!(effect, Effect::Toast { text, error: true, .. } if text.contains("нет в библиотеке")),
        )
    })
    .await;
    assert!(!a.engine.player.paused());
    assert!(b.engine.now.is_none());

    eprintln!("transfer to right");
    write_fixture(&right.join("fixture.wav"));
    // Reopen the indexed player after its missing file was removed from its in-memory index.
    b.engine.library = yamusic_core::library::Library::open(right.clone(), b.engine.paths.index_file.clone(), 0.0);
    a.engine.choose_lan_output(Some(&bid));
    wait(&mut a, &mut b, |a, b| {
        assert!(
            a.player.paused() || b.player.paused(),
            "both players became audible during the move"
        );
        a.player.paused() && !b.player.paused() && b.now.as_ref().is_some_and(|n| n.pos >= 2.0)
    })
    .await;
    assert_eq!(b.engine.now.as_ref().unwrap().track.id, b.track.id);
    assert_eq!(b.engine.queue.title, "LAN test left");
    assert!(!b.engine.player.paused());

    wait(&mut a, &mut b, |a, b| {
        a.lan_active_device().is_some_and(|(_, shared)| {
            shared.track.as_ref().is_some_and(|t| t.id == "42")
                && !shared.paused
                && shared.queue_index == Some(0)
                && shared.queue.len() == 1
        }) && b.lan_active_device().is_none()
    })
    .await;
    eprintln!("pause using left player");
    a.engine.set_playback_paused(true);
    wait(&mut a, &mut b, |a, b| a.playback_paused() && b.player.paused()).await;
    eprintln!("seek using left player");
    a.engine.seek_to(4.0);
    wait(&mut a, &mut b, |a, b| {
        a.lan_active_device()
            .is_some_and(|(_, shared)| (3_700..=4_250).contains(&shared.position()))
            && b.now.as_ref().is_some_and(|n| (3.7..=4.25).contains(&n.pos))
    })
    .await;
    eprintln!("transfer back to left");
    a.engine.choose_lan_output(None);
    wait(&mut a, &mut b, |a, b| {
        a.lan_active_device().is_none()
            && a.now.as_ref().is_some_and(|n| (3.7..=4.25).contains(&n.pos))
            && b.lan_active_device().is_some()
    })
    .await;
    assert!(a.engine.player.paused());
    eprintln!("resume using right player");
    b.engine.set_playback_paused(false);
    wait(&mut a, &mut b, |a, b| !a.player.paused() && !b.playback_paused()).await;
    assert!(b.engine.player.paused());
}
