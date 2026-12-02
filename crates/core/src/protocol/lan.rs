//! Direct LAN sessions over libp2p. Noise authenticates the persistent peer ID.

use std::collections::{HashMap, HashSet};
use std::io::{self, Write};
use std::net::Ipv4Addr;
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use std::time::{Duration, Instant};

use futures_util::StreamExt;
use libp2p::multiaddr::Protocol;
use libp2p::request_response::{self as rpc, Message, OutboundRequestId, ResponseChannel};
use libp2p::swarm::{ConnectionId, NetworkBehaviour, SwarmEvent};
use libp2p::{Multiaddr, PeerId, StreamProtocol, SwarmBuilder, connection_limits, identity, mdns, noise, tcp, yamux};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::sync::mpsc;

const PROBE_INTERVAL: Duration = Duration::from_secs(3);
const MAX_PEERS: usize = 64;
pub const QUEUE_LIMIT: usize = 200;
pub const START_TIMEOUT: Duration = Duration::from_secs(16);

#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
pub enum Control {
    Toggle,
    Pause(bool),
    Previous,
    PreviousTrack,
    Next,
    Seek(i32),
    Position(u64),
    Volume(i8),
    SetVolume(u8),
    Select { queue: u64, index: usize, keep_pause: bool },
    Repeat(bool),
    Shuffle(bool),
    Like,
    Dislike,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Track {
    pub id: String,
    pub title: String,
    pub artists: String,
    pub cover: Option<String>,
    pub duration_ms: u64,
    #[serde(default)]
    pub album: Option<Album>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Album {
    pub id: String,
    pub title: String,
    pub year: Option<i32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Now {
    pub claim: u64,
    pub serial: u64,
    pub track: Option<Track>,
    pub paused: bool,
    pub position_ms: u64,
    pub volume: u8,
    pub queue_id: u64,
    pub queue_start: usize,
    pub queue_index: Option<usize>,
    pub queue_title: String,
    pub queue: Vec<Track>,
    pub repeat: bool,
    pub liked: bool,
    pub shuffle: bool,
    pub wave: bool,
    pub has_prev: bool,
    pub has_next: bool,
    #[serde(default)]
    pub codec: String,
    #[serde(default)]
    pub rate: u32,
    #[serde(default)]
    pub bits: Option<u32>,
    #[serde(default)]
    pub resampled_to: Option<u32>,
    #[serde(skip, default = "Instant::now")]
    pub received_at: Instant,
}

impl Now {
    pub fn position(&self) -> u64 {
        let elapsed = if self.paused {
            0
        } else {
            self.received_at.elapsed().as_millis() as u64
        };
        let position = self.position_ms.saturating_add(elapsed);
        self.track
            .as_ref()
            .filter(|t| t.duration_ms > 0)
            .map_or(position, |t| position.min(t.duration_ms))
    }

    pub(crate) fn sanitize(&mut self) {
        let sanitize = |track: &mut Track| {
            track.title.retain(|c| !c.is_control());
            track.artists.retain(|c| !c.is_control());
            track.cover = track
                .cover
                .take()
                .filter(|cover| cover.len() < 256 && !cover.contains("://") && !cover.chars().any(char::is_control));
            if let Some(album) = &mut track.album {
                album.id.retain(|c| !c.is_control());
                album.title.retain(|c| !c.is_control());
            }
        };
        if let Some(track) = &mut self.track {
            sanitize(track);
        }
        self.queue.truncate(QUEUE_LIMIT);
        self.queue.iter_mut().for_each(sanitize);
        self.queue_title.retain(|c| !c.is_control());
        self.codec.retain(|c| !c.is_control());
    }
}

#[derive(Debug, Serialize, Deserialize)]
pub struct Transfer {
    pub claim: u64,
    pub ids: Vec<String>,
    pub index: usize,
    pub position_ms: u64,
    pub paused: bool,
    pub repeat_one: bool,
    pub shuffle: bool,
    pub title: String,
    pub wave: Option<Wave>,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct Wave {
    pub session: String,
    pub seeds: Vec<String>,
    pub account: String,
}

#[derive(Debug, Serialize, Deserialize)]
pub enum Request {
    Hello,
    Status,
    Control(Control),
    Transfer(Transfer),
    Commit(u64),
    Load(Transfer),
    Wave { seeds: Vec<String>, title: String },
    Move(String),
    State(Now),
}

#[derive(Debug, Serialize, Deserialize)]
pub enum Response {
    Hello { name: String, trusted: bool },
    Status(Option<Now>),
    Prepared,
    Transferred(Now),
    Ok,
    Error(String),
}

#[derive(Clone, Debug)]
pub struct Peer {
    pub id: PeerId,
    pub name: String,
    pub accepts_us: bool,
    pub online: bool,
    pub now: Option<Now>,
}

pub enum Event {
    Ready,
    Failed(String),
    Peers(Vec<Peer>),
    Request {
        peer: PeerId,
        request: Request,
        reply: ResponseChannel<Response>,
    },
    Result {
        peer: PeerId,
        tag: u64,
        result: Result<Response, String>,
    },
}

enum Command {
    Trust(HashSet<PeerId>),
    Publish(Now),
    Send { peer: PeerId, request: Request, tag: u64 },
    Reply(ResponseChannel<Response>, Response),
}

pub struct Handle {
    tx: mpsc::UnboundedSender<Command>,
    task: tokio::task::JoinHandle<()>,
    pub id: PeerId,
}

impl Drop for Handle {
    fn drop(&mut self) {
        self.task.abort();
    }
}

impl Handle {
    pub fn trust(&self, ids: HashSet<PeerId>) {
        let _ = self.tx.send(Command::Trust(ids));
    }

    pub fn publish(&self, now: Now) {
        let _ = self.tx.send(Command::Publish(now));
    }

    pub fn send(&self, peer: PeerId, request: Request, tag: u64) {
        let _ = self.tx.send(Command::Send { peer, request, tag });
    }

    pub fn reply(&self, channel: ResponseChannel<Response>, response: Response) {
        let _ = self.tx.send(Command::Reply(channel, response));
    }
}

pub fn fingerprint(peer: PeerId) -> String {
    let hash = Sha256::digest(peer.to_bytes());
    hex::encode_upper(&hash[..8])
}

fn load_key(path: &Path) -> io::Result<identity::Keypair> {
    fn read_key(path: &Path) -> io::Result<identity::Keypair> {
        identity::Keypair::from_protobuf_encoding(&std::fs::read(path)?).map_err(io::Error::other)
    }

    match read_key(path) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        result => return result,
    }
    let key = identity::Keypair::generate_ed25519();
    let data = key.to_protobuf_encoding().map_err(io::Error::other)?;
    let mut file = match std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(path)
    {
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => return read_key(path),
        result => result?,
    };
    file.write_all(&data)?;
    file.sync_all()?;
    Ok(key)
}

#[derive(NetworkBehaviour)]
struct Behaviour {
    limits: connection_limits::Behaviour,
    discovery: mdns::tokio::Behaviour,
    rpc: rpc::cbor::Behaviour<Request, Response>,
}

enum Outbound {
    Hello,
    Status,
    User(u64),
}

pub fn start(
    key_path: &Path,
    name: String,
    port: u16,
    trusted: HashSet<PeerId>,
    emit: impl Fn(Event) + Send + Sync + 'static,
) -> io::Result<Handle> {
    let key = load_key(key_path)?;
    let id = key.public().to_peer_id();
    let (tx, rx) = mpsc::unbounded_channel();
    let task = tokio::spawn(async move {
        if let Err(e) = run(key, name, port, trusted, rx, &emit).await {
            emit(Event::Failed(e.to_string()));
        }
    });
    Ok(Handle { tx, task, id })
}

async fn run(
    key: identity::Keypair,
    name: String,
    port: u16,
    mut trusted: HashSet<PeerId>,
    mut commands: mpsc::UnboundedReceiver<Command>,
    emit: &impl Fn(Event),
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let mut swarm = SwarmBuilder::with_existing_identity(key)
        .with_tokio()
        .with_tcp(
            tcp::Config::default().nodelay(true),
            noise::Config::new,
            yamux::Config::default,
        )?
        .with_behaviour(|key| {
            Ok(Behaviour {
                limits: connection_limits::Behaviour::new(
                    connection_limits::ConnectionLimits::default()
                        .with_max_pending_incoming(Some(16))
                        .with_max_established(Some(MAX_PEERS as u32))
                        .with_max_established_per_peer(Some(2)),
                ),
                discovery: mdns::tokio::Behaviour::new(
                    mdns::Config {
                        ttl: Duration::from_secs(24),
                        query_interval: PROBE_INTERVAL,
                        enable_ipv6: false,
                    },
                    key.public().to_peer_id(),
                )?,
                rpc: rpc::cbor::Behaviour::with_codec(
                    rpc::cbor::codec::Codec::default()
                        .set_request_size_maximum(512 * 1024)
                        .set_response_size_maximum(512 * 1024),
                    [(StreamProtocol::new("/yamusicrs/lan/2"), rpc::ProtocolSupport::Full)],
                    rpc::Config::default()
                        .with_request_timeout(Duration::from_secs(24))
                        .with_max_concurrent_streams(16),
                ),
            })
        })?
        .with_swarm_config(|cfg| cfg.with_idle_connection_timeout(Duration::from_secs(12)))
        .build();
    swarm.listen_on(Multiaddr::from(Ipv4Addr::UNSPECIFIED).with(Protocol::Tcp(port)))?;
    let mut discovered: HashMap<PeerId, HashSet<Multiaddr>> = HashMap::new();
    let mut peers = HashMap::<PeerId, (Peer, Instant)>::new();
    let mut requests = HashMap::<OutboundRequestId, Outbound>::new();
    let mut probing = HashSet::new();
    let mut connections = HashSet::<ConnectionId>::new();
    let mut timer = tokio::time::interval(PROBE_INTERVAL);
    timer.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    loop {
        match tokio::select! {
            event = swarm.select_next_some() => event,
            cmd = commands.recv() => {
                match cmd {
                    Some(Command::Trust(ids)) => trusted = ids,
                    Some(Command::Publish(now)) => {
                        for (&id, (peer, _)) in &peers {
                            if peer.online && peer.accepts_us && trusted.contains(&id) {
                                swarm.behaviour_mut().rpc.send_request(&id, Request::State(now.clone()));
                            }
                        }
                    }
                    Some(Command::Send { peer, request, tag }) => {
                        if trusted.contains(&peer) && peers.get(&peer).is_some_and(|(p, _)| p.online && p.accepts_us) {
                            requests.insert(swarm.behaviour_mut().rpc.send_request(&peer, request), Outbound::User(tag));
                        } else {
                            emit(Event::Result { peer, tag, result: Err("Устройство недоступно или сопряжение не подтверждено".into()) });
                        }
                    }
                    Some(Command::Reply(channel, response)) => {
                        let _ = swarm.behaviour_mut().rpc.send_response(channel, response);
                    }
                    None => break,
                }
                continue;
            }
            _ = timer.tick() => {
                peers.retain(|id, (peer, seen)| {
                    peer.online = seen.elapsed() < PROBE_INTERVAL * 3;
                    if !peer.online {
                        peer.now = None;
                        peer.accepts_us = false;
                    }
                    peer.online || discovered.contains_key(id)
                });
                emit(Event::Peers(peers.values().map(|(p, _)| p.clone()).collect()));
                for id in discovered.keys().copied() {
                    if probing.insert(id) {
                        requests.insert(swarm.behaviour_mut().rpc.send_request(&id, Request::Hello), Outbound::Hello);
                    }
                }
                continue;
            }
        } {
            SwarmEvent::NewListenAddr { .. } => emit(Event::Ready),
            SwarmEvent::ListenerClosed { reason, .. } => {
                reason?;
                break;
            }
            SwarmEvent::ConnectionEstablished {
                connection_id,
                peer_id,
                endpoint,
                ..
            } => {
                if is_lan(endpoint.get_remote_address()) {
                    connections.insert(connection_id);
                } else {
                    let _ = swarm.disconnect_peer_id(peer_id);
                }
            }
            SwarmEvent::ConnectionClosed { connection_id, .. } => {
                connections.remove(&connection_id);
            }
            SwarmEvent::Behaviour(BehaviourEvent::Discovery(mdns::Event::Discovered(entries))) => {
                for (id, addr) in entries {
                    if !is_lan(&addr) || (!discovered.contains_key(&id) && discovered.len() >= MAX_PEERS) {
                        continue;
                    }
                    let new_peer = !discovered.contains_key(&id);
                    discovered.entry(id).or_default().insert(addr);
                    if new_peer && probing.insert(id) {
                        requests.insert(
                            swarm.behaviour_mut().rpc.send_request(&id, Request::Hello),
                            Outbound::Hello,
                        );
                    }
                }
            }
            SwarmEvent::Behaviour(BehaviourEvent::Discovery(mdns::Event::Expired(entries))) => {
                for (id, addr) in entries {
                    if let Some(addrs) = discovered.get_mut(&id) {
                        addrs.remove(&addr);
                        if addrs.is_empty() {
                            discovered.remove(&id);
                        }
                    }
                }
            }
            SwarmEvent::Behaviour(BehaviourEvent::Rpc(rpc::Event::Message {
                peer,
                connection_id,
                message,
                ..
            })) if connections.contains(&connection_id) => match message {
                Message::Request { request, channel, .. } => {
                    let response = match request {
                        Request::Hello => Response::Hello {
                            name: name.clone(),
                            trusted: trusted.contains(&peer),
                        },
                        Request::State(now) if trusted.contains(&peer) => {
                            if remember_state(&mut peers, peer, now) {
                                emit(Event::Peers(peers.values().map(|(p, _)| p.clone()).collect()));
                            }
                            Response::Ok
                        }
                        request if trusted.contains(&peer) => {
                            emit(Event::Request {
                                peer,
                                request,
                                reply: channel,
                            });
                            continue;
                        }
                        _ => Response::Error("Подтвердите сопряжение на обоих устройствах".into()),
                    };
                    let _ = swarm.behaviour_mut().rpc.send_response(channel, response);
                }
                Message::Response { request_id, response } => match requests.remove(&request_id) {
                    Some(Outbound::Hello) => {
                        probing.remove(&peer);
                        if let Response::Hello {
                            name,
                            trusted: accepts_us,
                        } = response
                        {
                            let name = name.chars().filter(|c| !c.is_control()).take(64).collect();
                            let now = peers
                                .remove(&peer)
                                .and_then(|(p, _)| p.now)
                                .filter(|_| accepts_us && trusted.contains(&peer));
                            peers.insert(
                                peer,
                                (
                                    Peer {
                                        id: peer,
                                        name,
                                        accepts_us,
                                        online: true,
                                        now,
                                    },
                                    Instant::now(),
                                ),
                            );
                            if accepts_us && trusted.contains(&peer) {
                                requests.insert(
                                    swarm.behaviour_mut().rpc.send_request(&peer, Request::Status),
                                    Outbound::Status,
                                );
                            }
                            emit(Event::Peers(peers.values().map(|(p, _)| p.clone()).collect()));
                        }
                    }
                    Some(Outbound::Status) => {
                        if let Response::Status(Some(now)) = response
                            && remember_state(&mut peers, peer, now)
                        {
                            emit(Event::Peers(peers.values().map(|(p, _)| p.clone()).collect()));
                        }
                    }
                    Some(Outbound::User(tag)) => emit(Event::Result {
                        peer,
                        tag,
                        result: Ok(response),
                    }),
                    None => {}
                },
            },
            SwarmEvent::Behaviour(BehaviourEvent::Rpc(rpc::Event::OutboundFailure {
                peer,
                request_id,
                error,
                ..
            })) => match requests.remove(&request_id) {
                Some(Outbound::Hello) => {
                    probing.remove(&peer);
                }
                Some(Outbound::User(tag)) => emit(Event::Result {
                    peer,
                    tag,
                    result: Err(error.to_string()),
                }),
                _ => {}
            },
            _ => {}
        }
    }
    Err(io::Error::other("Локальное соединение закрыто").into())
}

fn remember_state(peers: &mut HashMap<PeerId, (Peer, Instant)>, id: PeerId, mut now: Now) -> bool {
    let Some((peer, _)) = peers.get_mut(&id) else {
        return false;
    };
    if peer
        .now
        .as_ref()
        .is_some_and(|state| (state.claim, state.serial) >= (now.claim, now.serial))
    {
        return false;
    }
    now.sanitize();
    peer.now = Some(now);
    true
}

fn is_lan(addr: &Multiaddr) -> bool {
    matches!(addr.iter().next(), Some(Protocol::Ip4(ip)) if local_ip(ip))
}

fn local_ip(ip: Ipv4Addr) -> bool {
    ip.is_private() || ip.is_link_local() || ip.is_loopback()
}
