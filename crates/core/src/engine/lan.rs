use std::collections::{HashMap, HashSet};
use std::time::{Duration, Instant, SystemTime};

use libp2p::PeerId;
use libp2p::request_response::ResponseChannel;

use super::{Effect, Engine, Msg, QueueKind, Track, err_str};
use crate::audio::{Source, Token};
use crate::fetch::Origin;
use crate::protocol::lan;
use lan::{Control, Event, Request, Response, Transfer};

#[derive(Clone, Debug)]
pub struct LanDevice {
    pub id: String,
    pub name: String,
    pub fingerprint: String,
    pub trusted: bool,
    pub paired: bool,
    pub online: bool,
}

type Reply = ResponseChannel<Response>;

struct Incoming {
    id: u64,
    peer: PeerId,
    transfer: Transfer,
    handoff: bool,
    reply: Reply,
    deadline: Instant,
    queue_generation: u64,
    requested: Option<Token>,
    playback: Option<(Token, f64)>,
    prepare: Option<tokio::task::JoinHandle<()>>,
}

struct Outgoing {
    id: u64,
    peer: PeerId,
    claim: u64,
    token: Token,
    phase: HandoffPhase,
}

enum HandoffPhase {
    Prepare,
    Commit { resume_on_rejection: bool, retried: bool },
}

struct Activation {
    peer: PeerId,
    claim: u64,
    token: Token,
    paused: bool,
    deadline: Instant,
}

#[derive(Default)]
pub(super) struct LanState {
    handle: Option<lan::Handle>,
    generation: u64,
    next_id: u64,
    ready: bool,
    error: Option<String>,
    peers: Vec<lan::Peer>,
    incoming: Option<Incoming>,
    outgoing: Option<Outgoing>,
    activation: Option<Activation>,
    owner: Option<(u64, PeerId)>,
    owner_state: Option<lan::Now>,
    published: Option<lan::Now>,
    serial: u64,
}

impl Engine {
    pub(super) fn lan_status(&self) -> String {
        if !self.cfg.lan {
            "выкл".into()
        } else if let Some(error) = &self.lan.error {
            format!("ошибка: {error}")
        } else if self.lan.ready {
            let count = self
                .lan
                .peers
                .iter()
                .filter(|p| p.online && p.accepts_us && self.cfg.lan_trusted.contains_key(&p.id.to_string()))
                .count();
            format!("устройств на связи: {count}")
        } else {
            "запуск…".into()
        }
    }

    pub(super) fn start_lan(&mut self) {
        if !self.cfg.lan || self.lan.handle.is_some() {
            return;
        }
        self.lan.generation += 1;
        self.lan.error = None;
        let generation = self.lan.generation;
        let name = self.yn_title.clone().unwrap_or_else(|| {
            std::fs::read_to_string("/proc/sys/kernel/hostname")
                .map(|name| name.trim().to_owned())
                .unwrap_or_else(|_| "YaMusicRS".into())
        });
        let path = self.paths.token_file.with_file_name("lan-identity");
        let tx = self.tx.clone();
        let started = std::fs::create_dir_all(path.parent().unwrap_or(std::path::Path::new("."))).and_then(|()| {
            lan::start(&path, name, self.cfg.lan_port, self.lan_trusted(), move |event| {
                let _ = tx.send(Msg::Lan(generation, event));
            })
        });
        match started {
            Ok(handle) => self.lan.handle = Some(handle),
            Err(error) => self.lan.error = Some(error.to_string()),
        }
    }

    pub(super) fn stop_lan(&mut self) {
        self.cancel_lan_receive("Локальный протокол выключен");
        self.lan.handle = None;
        self.lan.peers.clear();
        self.lan.outgoing = None;
        self.lan.activation = None;
        self.lan.owner = None;
        self.lan.owner_state = None;
        self.lan.published = None;
        self.lan.ready = false;
        self.lan.error = None;
        self.lan.generation += 1;
    }

    fn lan_trusted(&self) -> HashSet<PeerId> {
        self.cfg.lan_trusted.keys().filter_map(|id| id.parse().ok()).collect()
    }

    pub fn lan_fingerprint(&self) -> Option<String> {
        self.lan.handle.as_ref().map(|h| lan::fingerprint(h.id))
    }

    pub fn lan_devices(&self) -> Vec<LanDevice> {
        let mut devices: Vec<_> = self
            .lan
            .peers
            .iter()
            .map(|peer| {
                let id = peer.id.to_string();
                let trusted = self.cfg.lan_trusted.contains_key(&id);
                let paired = trusted && peer.accepts_us && peer.online;
                LanDevice {
                    id,
                    name: peer.name.clone(),
                    fingerprint: lan::fingerprint(peer.id),
                    trusted,
                    paired,
                    online: peer.online,
                }
            })
            .collect();
        for (id, name) in &self.cfg.lan_trusted {
            if devices.iter().any(|peer| peer.id == *id) {
                continue;
            }
            if let Ok(peer) = id.parse() {
                devices.push(LanDevice {
                    id: id.clone(),
                    name: name.clone(),
                    fingerprint: lan::fingerprint(peer),
                    trusted: true,
                    paired: false,
                    online: false,
                });
            }
        }
        devices.sort_by(|a, b| a.name.cmp(&b.name).then(a.id.cmp(&b.id)));
        devices
    }

    pub fn set_lan_trust(&mut self, id: &str, trusted: bool) {
        let Ok(peer) = id.parse::<PeerId>() else { return };
        if trusted {
            let Some(p) = self.lan.peers.iter().find(|p| p.id == peer && p.online) else {
                return;
            };
            self.cfg.lan_trusted.insert(id.to_owned(), p.name.clone());
        } else {
            self.cfg.lan_trusted.remove(id);
            if self.lan.incoming.as_ref().is_some_and(|pending| pending.peer == peer) {
                self.cancel_lan_receive("Сопряжение отменено");
            }
            if self.lan.activation.as_ref().is_some_and(|pending| pending.peer == peer) {
                self.lan.activation = None;
            }
            if self.lan.outgoing.as_ref().is_some_and(|pending| pending.peer == peer) {
                self.lan.outgoing = None;
            }
        }
        self.cfg.save(&self.paths);
        if let Some(handle) = &self.lan.handle {
            handle.trust(self.lan_trusted());
        }
    }

    fn lan_tag(&mut self) -> u64 {
        self.lan.next_id += 1;
        self.lan.next_id
    }

    pub fn choose_lan_output(&mut self, target: Option<&str>) {
        let Some(handle) = &self.lan.handle else { return };
        let target = match target {
            Some(target) => match target.parse::<PeerId>() {
                Ok(target) => target,
                Err(_) => return,
            },
            None => handle.id,
        };
        if let Some((owner, _)) = self.lan_active_device() {
            if owner != target {
                self.lan_send(owner, Request::Move(target.to_string()));
            }
        } else if target != handle.id
            && let Err(error) = self.lan_transfer_to(target)
        {
            self.toast_err(error);
        }
    }

    pub fn lan_active_device(&self) -> Option<(PeerId, &lan::Now)> {
        let (_, owner) = self.lan.owner?;
        let handle = self.lan.handle.as_ref()?;
        if owner == handle.id
            || !self.lan.peers.iter().any(|p| p.id == owner && p.online && p.accepts_us)
            || !self.cfg.lan_trusted.contains_key(&owner.to_string())
        {
            return None;
        }
        Some((owner, self.lan.owner_state.as_ref()?))
    }

    pub fn lan_session_active(&self) -> bool {
        self.lan_active_device().is_some()
            || (self.lan.published.is_some()
                && self
                    .lan
                    .peers
                    .iter()
                    .any(|p| p.online && p.accepts_us && self.cfg.lan_trusted.contains_key(&p.id.to_string())))
    }

    pub fn lan_remote(&self) -> Option<(String, &lan::Now)> {
        let (id, state) = self.lan_active_device()?;
        let peer = self.lan.peers.iter().find(|peer| peer.id == id)?;
        Some((peer.name.clone(), state))
    }

    pub fn lan_forward(&mut self, action: Control) -> bool {
        if let Some((owner, _)) = self.lan_active_device() {
            self.lan_send(owner, Request::Control(action));
            return true;
        }
        false
    }

    pub(super) fn lan_start_list(&mut self, tracks: &[Track], index: usize, title: &str) -> bool {
        let Some((owner, state)) = self.lan_active_device() else {
            return false;
        };
        if tracks.iter().any(|track| track.preview) {
            return false;
        }
        let (start, end) = queue_window(tracks.len(), index);
        let transfer = Transfer {
            claim: 0,
            ids: tracks[start..end].iter().map(Track::full_id).collect(),
            index: index - start,
            position_ms: 0,
            paused: false,
            repeat_one: state.repeat,
            shuffle: state.shuffle,
            title: title.chars().take(160).collect(),
            wave: None,
        };
        self.lan_send(owner, Request::Load(transfer));
        true
    }

    pub(super) fn lan_start_wave(&mut self, seeds: &[String], title: &str) -> bool {
        let Some((owner, _)) = self.lan_active_device() else {
            return false;
        };
        self.lan_send(
            owner,
            Request::Wave {
                seeds: seeds.to_vec(),
                title: title.into(),
            },
        );
        true
    }

    pub fn lan_select_queue(&mut self, index: usize, keep_pause: bool) -> bool {
        let Some((_, state)) = self.lan_active_device() else {
            return false;
        };
        if index < state.queue.len()
            && let Some(index) = state.queue_start.checked_add(index)
        {
            self.lan_forward(Control::Select {
                queue: state.queue_id,
                index,
                keep_pause,
            });
        }
        true
    }

    fn next_claim(&self) -> u64 {
        let time = SystemTime::now()
            .duration_since(SystemTime::UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as u64;
        self.lan
            .owner
            .map_or(time, |(claim, _)| time.max(claim.saturating_add(1)))
    }

    fn lan_send(&mut self, peer: PeerId, request: Request) {
        let id = self.lan_tag();
        if let Some(handle) = &self.lan.handle {
            handle.send(peer, request, id);
        }
    }

    fn lan_transfer_to(&mut self, peer: PeerId) -> Result<(), String> {
        if self.lan.incoming.is_some() || self.lan.outgoing.is_some() || self.lan.activation.is_some() {
            return Err("Дождитесь окончания переноса".into());
        }
        let Some(now) = &self.now else {
            return Err("Сначала включите трек".into());
        };
        let Some((generation, index, _)) = self.tokens.get(&now.token) else {
            return Err("Текущая очередь недоступна".into());
        };
        if *generation != self.queue.generation
            || self.loading_track.is_some()
            || self.queue.items.iter().any(|t| t.preview)
        {
            return Err("Эту очередь пока нельзя перенести".into());
        }
        let (start, end) = queue_window(self.queue.items.len(), *index);
        let wave = match (&self.queue.kind, &self.client) {
            (QueueKind::Wave { session, .. }, Some(client)) => Some(lan::Wave {
                session: session.clone(),
                seeds: self.wave.active_seeds.clone().unwrap_or_default(),
                account: client.uid.clone(),
            }),
            _ => None,
        };
        let transfer = Transfer {
            claim: self.next_claim(),
            ids: self.queue.items[start..end].iter().map(Track::full_id).collect(),
            index: index - start,
            position_ms: (now.pos * 1000.0) as u64,
            paused: self.player.paused(),
            repeat_one: self.repeat_one,
            shuffle: self.shuffle,
            title: self.queue.title.chars().take(160).collect(),
            wave,
        };
        let token = now.token;
        let id = self.lan_tag();
        let Some(handle) = &self.lan.handle else {
            return Err("Локальный протокол выключен".into());
        };
        self.lan.outgoing = Some(Outgoing {
            id,
            peer,
            claim: transfer.claim,
            token,
            phase: HandoffPhase::Prepare,
        });
        handle.send(peer, Request::Transfer(transfer), id);
        Ok(())
    }

    pub(super) fn on_lan(&mut self, generation: u64, event: Event) {
        if generation != self.lan.generation {
            return;
        }
        match event {
            Event::Ready => self.lan.ready = true,
            Event::Failed(error) => {
                self.stop_lan();
                self.lan.error = Some(error);
            }
            Event::Peers(peers) => {
                self.lan.peers = peers;
                if let Some((peer, state)) = self
                    .lan
                    .peers
                    .iter()
                    .filter(|peer| {
                        peer.online && peer.accepts_us && self.cfg.lan_trusted.contains_key(&peer.id.to_string())
                    })
                    .filter_map(|peer| peer.now.as_ref().map(|now| (peer.id, now)))
                    .max_by_key(|(peer, state)| (state.claim, *peer))
                {
                    self.observe_owner(peer, state.clone());
                }
            }
            Event::Request { peer, request, reply } => self.on_lan_request(peer, request, reply),
            Event::Result { peer, tag, result } => {
                if let Some(outgoing) = self
                    .lan
                    .outgoing
                    .take_if(|pending| pending.id == tag && pending.peer == peer)
                {
                    self.on_handoff_result(outgoing, result);
                } else {
                    match result {
                        Ok(Response::Ok) => {}
                        Ok(Response::Error(error)) | Err(error) => {
                            self.toast_err(format!("Локальная сеть: {}", clean(&error, 180)));
                        }
                        _ => self.toast_err("Локальная сеть: неожиданный ответ".into()),
                    }
                }
            }
        }
    }

    fn on_handoff_result(&mut self, mut out: Outgoing, result: Result<Response, String>) {
        match (result, &out.phase) {
            (Ok(Response::Prepared), HandoffPhase::Prepare) => {
                if self.now.as_ref().is_none_or(|now| now.token != out.token) || self.loading_track.is_some() {
                    return self.toast_err("Трек изменился во время переноса".into());
                }
                let was_playing = !self.player.paused();
                self.pause_for_handoff();
                out.phase = HandoffPhase::Commit {
                    resume_on_rejection: was_playing,
                    retried: false,
                };
                self.send_commit(out);
            }
            (Ok(Response::Transferred(state)), HandoffPhase::Commit { .. }) if state.claim == out.claim => {
                self.observe_owner(out.peer, state);
            }
            (
                Err(_),
                HandoffPhase::Commit {
                    resume_on_rejection,
                    retried: false,
                },
            ) => {
                out.phase = HandoffPhase::Commit {
                    resume_on_rejection: *resume_on_rejection,
                    retried: true,
                };
                self.send_commit(out);
            }
            (Ok(Response::Error(error)), HandoffPhase::Prepare) | (Err(error), HandoffPhase::Prepare) => {
                self.toast_err(format!("Локальная сеть: {}", clean(&error, 180)));
            }
            (
                Ok(Response::Error(error)),
                HandoffPhase::Commit {
                    resume_on_rejection,
                    retried,
                },
            ) => {
                // After a lost acknowledgement the target may already have started. Stay paused
                // until it reports its state or the user explicitly resumes here.
                if *resume_on_rejection
                    && !retried
                    && self.now.as_ref().is_some_and(|now| now.token == out.token)
                    && self.lan_active_device().is_none()
                {
                    self.toggle_pause();
                }
                self.toast_err(format!("Локальная сеть: {}", clean(&error, 180)));
            }
            _ => self.toast_err("Перенос не подтверждён".into()),
        }
    }

    fn send_commit(&mut self, mut out: Outgoing) {
        out.id = self.lan_tag();
        if let Some(handle) = &self.lan.handle {
            handle.send(out.peer, Request::Commit(out.claim), out.id);
            self.lan.outgoing = Some(out);
        }
    }

    fn pause_for_handoff(&mut self) {
        if !self.player.paused() {
            self.player.set_paused(true);
            let pos = self.now.as_ref().map_or(0.0, |now| now.pos);
            self.emit(Effect::Playback { playing: false, pos });
        }
    }

    fn commit_handoff(&mut self, peer: PeerId, claim: u64) -> Response {
        if let Some(handle) = &self.lan.handle
            && self.lan.owner == Some((claim, handle.id))
            && let Some(state) = &self.lan.published
        {
            return Response::Transferred(state.clone());
        }
        let Some(activation) = self.lan.activation.take_if(|a| a.peer == peer && a.claim == claim) else {
            return Response::Error("Принимающий плеер больше не готов".into());
        };
        if Instant::now() >= activation.deadline
            || self.now.as_ref().is_none_or(|now| now.token != activation.token)
            || self.lan.owner.is_some_and(|(rev, _)| rev >= claim)
        {
            return Response::Error("Принимающий плеер больше не готов".into());
        }
        let Some(handle) = &self.lan.handle else {
            return Response::Error("Локальный протокол выключен".into());
        };
        self.lan.owner = Some((claim, handle.id));
        self.lan.owner_state = None;
        self.lan.published = None;
        self.player.set_paused(activation.paused);
        let pos = self.now.as_ref().map_or(0.0, |now| now.pos);
        self.emit(Effect::Playback {
            playing: !activation.paused,
            pos,
        });
        self.lan_sync();
        self.lan.published.clone().map_or_else(
            || Response::Error("Состояние плеера недоступно".into()),
            Response::Transferred,
        )
    }

    fn on_lan_request(&mut self, peer: PeerId, request: Request, reply: Reply) {
        if !self.cfg.lan_trusted.contains_key(&peer.to_string()) {
            return self.lan_reply(reply, Response::Error("Устройство не сопряжено".into()));
        }
        let response = match request {
            Request::Hello | Request::State(_) => return,
            Request::Status => Response::Status(self.lan.published.clone()),
            Request::Commit(claim) => self.commit_handoff(peer, claim),
            Request::Control(_) | Request::Move(_) | Request::Load(_) | Request::Wave { .. }
                if self.lan_active_device().is_some() =>
            {
                Response::Error("Музыка уже играет на другом устройстве".into())
            }
            Request::Control(action) => {
                match action {
                    Control::Toggle => self.toggle_pause(),
                    Control::Pause(paused) => {
                        if self.player.paused() != paused {
                            self.toggle_pause();
                        }
                    }
                    Control::Previous => self.prev(),
                    Control::PreviousTrack => self.prev_track(),
                    Control::Next => self.next(),
                    Control::Seek(seconds) => self.seek_by(f64::from(seconds.clamp(-120, 120))),
                    Control::Position(ms) => self.seek_to(ms as f64 / 1000.0),
                    Control::Volume(steps) => {
                        self.set_volume(self.player.volume() + f32::from(steps.clamp(-10, 10)) * 0.05)
                    }
                    Control::SetVolume(volume) => self.set_volume(f32::from(volume) / 100.0),
                    Control::Select {
                        queue,
                        index,
                        keep_pause,
                    } => {
                        if queue != self.queue.generation || index >= self.queue.items.len() {
                            return self.lan_reply(reply, Response::Error("Очередь уже изменилась".into()));
                        }
                        self.play_index_at(index, 0.0, keep_pause && self.player.paused());
                    }
                    Control::Repeat(on) => self.set_repeat_one(on),
                    Control::Shuffle(on) => self.set_shuffle(on),
                    Control::Like => self.toggle_playing_like(),
                    Control::Dislike => self.dislike_current(),
                }
                Response::Ok
            }
            Request::Move(target) => {
                match target
                    .parse::<PeerId>()
                    .ok()
                    .filter(|target| self.cfg.lan_trusted.contains_key(&target.to_string()))
                {
                    Some(target) => match self.lan_transfer_to(target) {
                        Ok(()) => Response::Ok,
                        Err(error) => Response::Error(error),
                    },
                    None => Response::Error("Устройство не сопряжено с текущим плеером".into()),
                }
            }
            Request::Wave { seeds, title } => {
                self.start_wave(
                    seeds.into_iter().filter(|seed| seed.len() <= 160).take(20).collect(),
                    clean(&title, 160),
                );
                Response::Ok
            }
            Request::Transfer(transfer) => return self.lan_receive(peer, transfer, true, reply),
            Request::Load(transfer) => return self.lan_receive(peer, transfer, false, reply),
        };
        self.lan_reply(reply, response);
    }

    fn lan_reply(&self, reply: Reply, response: Response) {
        if let Some(handle) = &self.lan.handle {
            handle.reply(reply, response);
        }
    }

    fn lan_receive(&mut self, peer: PeerId, transfer: Transfer, handoff: bool, reply: Reply) {
        if handoff && self.lan.owner.is_some_and(|(claim, _)| claim >= transfer.claim) {
            return self.lan_reply(reply, Response::Error("У сессии уже более новое состояние".into()));
        }
        if self.lan.incoming.is_some()
            || self.lan.outgoing.is_some()
            || self.lan.activation.is_some()
            || self.loading_track.is_some()
        {
            return self.lan_reply(
                reply,
                Response::Error("Устройство уже загружает трек или переносит очередь".into()),
            );
        }
        if transfer.index >= transfer.ids.len()
            || transfer.ids.len() > lan::QUEUE_LIMIT
            || transfer.ids.iter().any(|id| {
                id.is_empty() || id.len() > 100 || !id.bytes().all(|b| b.is_ascii_alphanumeric() || b"_:-".contains(&b))
            })
        {
            return self.lan_reply(reply, Response::Error("Некорректная очередь".into()));
        }
        let Some(opener) = self.opener() else {
            return self.lan_reply(reply, Response::Error("Принимающий плеер ещё не готов".into()));
        };
        let requested_ids: HashSet<_> = transfer.ids.iter().collect();
        let mut cached = HashMap::new();
        for track in self
            .queue
            .items
            .iter()
            .chain(self.snapshot.library_tracks.values())
            .filter(|t| !t.preview)
        {
            let id = track.full_id();
            if requested_ids.contains(&id) {
                cached.entry(id).or_insert_with(|| track.clone());
            }
            if requested_ids.contains(&track.id) {
                cached.entry(track.id.clone()).or_insert_with(|| track.clone());
            }
        }
        let client = self.client();
        let ids = transfer.ids.clone();
        let index = transfer.index;
        let tx = self.tx.clone();
        let id = self.lan_tag();
        let prepare = tokio::spawn(async move {
            let result = async {
                let missing: Vec<_> = ids.iter().filter(|id| !cached.contains_key(*id)).cloned().collect();
                let fetched = match (missing.is_empty(), client) {
                    (true, _) => Vec::new(),
                    (false, Some(client)) => client.tracks(&missing).await.map_err(err_str)?,
                    _ => return Err("Очередь недоступна без интернета".into()),
                };
                let mut by_id = HashMap::new();
                for track in &fetched {
                    by_id.insert(track.full_id(), track);
                    by_id.entry(track.id.clone()).or_insert(track);
                }
                let queue: Vec<_> = ids
                    .iter()
                    .map(|id| {
                        cached
                            .get(id)
                            .or_else(|| by_id.get(id).copied())
                            .or_else(|| by_id.get(id.split(':').next().unwrap_or_default()).copied())
                            .cloned()
                            .ok_or_else(|| "Один из треков очереди недоступен".to_owned())
                    })
                    .collect::<Result<_, _>>()?;
                let (source, origin) = opener.open(&queue[index]).await.map_err(err_str)?;
                Ok((queue, source, origin))
            }
            .await;
            if let Err(error) = tx.send(Msg::LanPrepared { id, result })
                && let Msg::LanPrepared {
                    result: Ok((_, source, _)),
                    ..
                } = error.0
            {
                source.cancel();
            }
        });
        self.lan.incoming = Some(Incoming {
            id,
            peer,
            transfer,
            handoff,
            reply,
            deadline: Instant::now() + lan::START_TIMEOUT,
            queue_generation: self.queue.generation,
            requested: self.requested,
            playback: None,
            prepare: Some(prepare),
        });
    }

    pub(super) fn on_lan_prepared(&mut self, id: u64, result: Result<(Vec<Track>, Source, Origin), String>) {
        let Some(pending) = self.lan.incoming.as_mut().filter(|pending| pending.id == id) else {
            if let Ok((_, source, _)) = result {
                source.cancel();
            }
            return;
        };
        if pending.deadline <= Instant::now()
            || pending.queue_generation != self.queue.generation
            || pending.requested != self.requested
            || !pending.reply.is_open()
        {
            if let Ok((_, source, _)) = result {
                source.cancel();
            }
            return self.cancel_lan_receive("Воспроизведение изменилось во время подготовки");
        }
        let (tracks, source, origin) = match result {
            Ok(value) => value,
            Err(error) => return self.cancel_lan_receive(&error),
        };
        let transfer = &pending.transfer;
        let mut title = clean(&transfer.title, 160);
        if title.is_empty() {
            title = "С другого устройства".into();
        }
        let kind = if let Some(wave) = &transfer.wave
            && self.client.as_ref().is_some_and(|client| client.uid == wave.account)
            && !wave.session.is_empty()
        {
            self.wave.active_seeds = Some(wave.seeds.clone());
            self.wave.active_name = Some(title.clone());
            QueueKind::Wave {
                session: wave.session.clone(),
                batch: None,
            }
        } else {
            QueueKind::List
        };
        let index = transfer.index;
        let duration = tracks[index].duration_secs();
        let position = transfer.position_ms.min(86_400_000) as f64 / 1000.0;
        let position = if duration > 0.0 {
            position.min((duration - 0.5).max(0.0))
        } else {
            position
        };
        let paused = pending.handoff || transfer.paused;
        self.repeat_one = transfer.repeat_one;
        self.shuffle = transfer.shuffle;
        self.replace_queue(tracks, kind, title);
        let Some((token, _)) = self.request_index(index, paused) else {
            return;
        };
        self.yn_remote_start = true;
        self.lan.incoming.as_mut().expect("pending LAN transfer").playback = Some((token, position));
        self.on_opened(token, false, position, Ok((source, origin)));
    }

    pub(super) fn lan_tick(&mut self) {
        if self
            .lan
            .activation
            .as_ref()
            .is_some_and(|a| a.deadline <= Instant::now())
        {
            self.lan.activation = None;
        }
        if self.lan.incoming.as_ref().is_some_and(|pending| {
            pending.deadline <= Instant::now()
                || !pending.reply.is_open()
                || pending.playback.is_some_and(|(token, _)| self.requested != Some(token))
        }) {
            self.cancel_lan_receive("Перенос отменён или загрузка заняла слишком много времени");
        }
    }

    pub(super) fn lan_track_ready(&mut self, token: Token, position: f64) {
        if let Some(mut pending) = self.lan.incoming.take_if(|pending| {
            pending
                .playback
                .is_some_and(|(requested, start)| requested == token && position >= (start - 0.75).max(0.0))
        }) {
            // The preparation has completed, so its task no longer needs cancellation.
            pending.prepare.take();
            if pending.handoff {
                self.lan.activation = Some(Activation {
                    peer: pending.peer,
                    claim: pending.transfer.claim,
                    token,
                    paused: pending.transfer.paused,
                    deadline: Instant::now() + Duration::from_secs(28),
                });
                self.lan_reply(pending.reply, Response::Prepared);
            } else {
                self.lan_reply(pending.reply, Response::Ok);
            }
        }
    }

    fn observe_owner(&mut self, peer: PeerId, mut state: lan::Now) {
        state.sanitize();
        let key = (state.claim, peer);
        if self.lan.owner.is_some_and(|owner| owner > key) || self.lan.incoming.is_some() {
            return;
        }
        if self
            .lan
            .outgoing
            .as_ref()
            .is_some_and(|out| out.peer == peer && out.claim == state.claim)
        {
            return;
        }
        if self.lan.owner != Some(key) {
            self.lan.owner = Some(key);
            self.lan.owner_state = None;
            self.lan.published = None;
            self.pause_for_handoff();
            if self.loading_track.is_some() {
                self.requested = None;
                self.loading_track = None;
                self.start_paused = None;
            }
            self.next_loaded = None;
            self.player.clear_next();
        }
        if self
            .lan
            .owner_state
            .as_ref()
            .is_none_or(|old| old.serial < state.serial)
        {
            self.lan.owner_state = Some(state);
        }
    }

    pub(super) fn lan_sync(&mut self) {
        let Some(handle) = &self.lan.handle else { return };
        if self.lan.incoming.is_some() || self.lan.activation.is_some() {
            return;
        }
        let me = handle.id;
        if self.lan.owner.is_none_or(|(_, owner)| owner != me) {
            let paired = self
                .lan
                .peers
                .iter()
                .any(|p| p.online && p.accepts_us && self.cfg.lan_trusted.contains_key(&p.id.to_string()));
            if !paired || self.lan_active_device().is_some() || self.now.is_none() || self.player.paused() {
                return;
            }
            let claim = self.next_claim();
            self.lan.owner = Some((claim, me));
            self.lan.owner_state = None;
            self.lan.published = None;
        }
        let Some((claim, _)) = self.lan.owner else { return };
        let volume = (self.player.volume() * 100.0).round() as u8;
        let paused = self.player.paused() || self.now.is_none();
        let track = self.now.as_ref().map(|n| &n.track);
        let position_ms = self.now.as_ref().map_or(0, |n| (n.pos * 1000.0) as u64);
        let queue_index = self
            .now
            .as_ref()
            .and_then(|n| self.tokens.get(&n.token))
            .and_then(|(generation, index, _)| (*generation == self.queue.generation).then_some(*index));
        let (start, end) = queue_window(self.queue.items.len(), queue_index.unwrap_or(0));
        let info = self.now.as_ref().map(|now| &now.info);
        let old = self.lan.published.as_ref();
        let same_queue = old.is_some_and(|old| {
            old.queue_id == self.queue.generation && old.queue_start == start && old.queue.len() == end - start
        });
        if same_queue
            && old.is_some_and(|old| {
                old.queue_index == queue_index
                    && old.paused == paused
                    && old.volume == volume
                    && old.repeat == self.repeat_one
                    && old.shuffle == self.shuffle
                    && old.liked == track.is_some_and(|t| self.is_liked(t))
                    && old.track.as_ref().map(|t| t.id.as_str()) == track.map(|t| t.id.as_str())
                    && old.codec == info.map_or("", |i| i.codec.as_str())
                    && old.rate == info.map_or(0, |i| i.rate)
                    && old.bits == info.and_then(|i| i.bits)
                    && old.resampled_to == info.and_then(|i| i.resampled_to)
                    && if paused {
                        old.position_ms == position_ms
                    } else {
                        old.received_at.elapsed() < Duration::from_secs(3) && old.position().abs_diff(position_ms) < 500
                    }
            })
        {
            return;
        }
        self.lan.serial += 1;
        let state = lan::Now {
            claim,
            serial: self.lan.serial,
            track: track.map(track_summary),
            paused,
            position_ms,
            volume,
            queue_id: self.queue.generation,
            queue_start: start,
            queue_index,
            queue_title: clean(&self.queue.title, 160),
            queue: if let Some(old) = old.filter(|_| same_queue) {
                old.queue.clone()
            } else {
                self.queue.items[start..end].iter().map(track_summary).collect()
            },
            repeat: self.repeat_one,
            liked: track.is_some_and(|t| self.is_liked(t)),
            shuffle: self.shuffle,
            wave: matches!(self.queue.kind, QueueKind::Wave { .. } | QueueKind::OfflineWave),
            has_prev: queue_index.is_some_and(|i| i > 0),
            has_next: queue_index.is_some_and(|i| (i + 1..self.queue.items.len()).any(|i| self.playable(i)))
                || matches!(self.queue.kind, QueueKind::Wave { .. }),
            codec: info.map_or_else(String::new, |i| i.codec.clone()),
            rate: info.map_or(0, |i| i.rate),
            bits: info.and_then(|i| i.bits),
            resampled_to: info.and_then(|i| i.resampled_to),
            received_at: Instant::now(),
        };
        handle.publish(state.clone());
        self.lan.published = Some(state);
    }

    pub(super) fn lan_track_failed(&mut self, token: Token) {
        if self
            .lan
            .incoming
            .as_ref()
            .is_some_and(|pending| pending.playback.is_some_and(|(requested, _)| requested == token))
        {
            self.cancel_lan_receive("Принимающее устройство не смогло начать воспроизведение");
        }
    }

    fn cancel_lan_receive(&mut self, error: &str) {
        if let Some(mut pending) = self.lan.incoming.take() {
            if let Some(task) = pending.prepare.take() {
                task.abort();
            }
            if let Some((token, _)) = pending.playback
                && self.requested == Some(token)
            {
                self.requested = None;
                self.loading_track = None;
                self.start_paused = None;
                self.yn_remote_start = false;
                self.player.stop();
                self.now = None;
                self.emit(Effect::Playback {
                    playing: false,
                    pos: 0.0,
                });
            }
            let Incoming { reply, .. } = pending;
            self.lan_reply(reply, Response::Error(clean(error, 180)));
        }
    }
}

fn queue_window(len: usize, index: usize) -> (usize, usize) {
    let start = index
        .saturating_sub(lan::QUEUE_LIMIT / 2)
        .min(len.saturating_sub(lan::QUEUE_LIMIT));
    (start, (start + lan::QUEUE_LIMIT).min(len))
}

fn track_summary(track: &Track) -> lan::Track {
    lan::Track {
        id: track.id.clone(),
        title: clean(&track.full_title(), 100),
        artists: clean(&track.artist_names(), 80),
        cover: track.cover_uri().filter(|cover| cover.len() < 256).map(str::to_owned),
        duration_ms: track.duration_ms.unwrap_or(0),
        album: track.album().map(|album| lan::Album {
            id: album.id.clone(),
            title: album.full_title(),
            year: album.year,
        }),
    }
}

fn clean(text: &str, limit: usize) -> String {
    text.chars().filter(|c| !c.is_control()).take(limit).collect()
}
