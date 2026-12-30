use opus_pure::{Application, OpusEncoder, MAX_PACKET_BYTES};
use rand::RngCore;
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;
use std::net::{IpAddr, SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use tauri::{AppHandle, Emitter, State};
use wasapi::{DeviceEnumerator, Direction, SampleType, StreamMode, WaveFormat};

const PORT: u16 = 45_820;
const SAMPLE_RATE: u32 = 48_000;
const CHANNELS: usize = 2;
const FRAME_SAMPLES: usize = 960;
const FRAME_BYTES: usize = FRAME_SAMPLES * CHANNELS * 4;
const PACKET_HEADER_SIZE: usize = 32;
const HEARTBEAT_TIMEOUT: Duration = Duration::from_secs(6);
const KEEPALIVE_INTERVAL: Duration = Duration::from_millis(200);

#[derive(Default)]
struct AppState {
    session: Mutex<Option<StreamSession>>,
}

struct StreamSession {
    stop: Arc<AtomicBool>,
    worker: JoinHandle<()>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct StartupInfo {
    address: IpAddr,
    audio_source: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SessionInfo {
    address: IpAddr,
    session_key: String,
    bitrate: u32,
}

#[derive(Clone, Serialize)]
struct StreamStatus {
    state: &'static str,
    message: Option<String>,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct StreamStats {
    rate_kbps: u32,
    packets: u64,
}

#[derive(Deserialize)]
struct ControlMessage {
    #[serde(rename = "type")]
    kind: String,
    protocol: String,
    token: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct WelcomeMessage {
    #[serde(rename = "type")]
    kind: &'static str,
    protocol: &'static str,
    codec: &'static str,
    sample_rate: u32,
    channels: u8,
    frame_duration_ms: u8,
    bitrate_bps: u32,
    fec: bool,
    packet_loss_target_percent: u8,
    stream_port: u16,
    session_id: String,
}

#[tauri::command]
fn get_startup_info() -> Result<StartupInfo, String> {
    windows_core::init_mta().map_err(|error| error.to_string())?;
    let enumerator = DeviceEnumerator::new().map_err(|error| error.to_string())?;
    let device = enumerator
        .get_default_device(Direction::Render)
        .map_err(|error| format!("No default playback device was found: {error}"))?;
    let audio_source = device
        .get_friendlyname()
        .map_err(|error| error.to_string())?;
    let address = local_network_address()?;

    Ok(StartupInfo {
        address,
        audio_source,
    })
}

#[tauri::command]
fn start_stream(
    app: AppHandle,
    state: State<'_, AppState>,
    bitrate: u32,
) -> Result<SessionInfo, String> {
    if !is_supported_bitrate(bitrate) {
        return Err("Choose one of the available stream quality presets.".to_string());
    }

    let mut session = state
        .session
        .lock()
        .map_err(|_| "Stream state is unavailable.".to_string())?;
    if session.is_some() {
        return Err("A stream is already running.".to_string());
    }

    let socket = UdpSocket::bind(("0.0.0.0", PORT))
        .map_err(|error| format!("Could not open UDP port {PORT}: {error}"))?;
    socket
        .set_read_timeout(Some(KEEPALIVE_INTERVAL))
        .map_err(|error| format!("Could not configure the audio network socket: {error}"))?;

    let address = local_network_address()?;
    let session_key = create_session_key();
    let worker_stop = Arc::new(AtomicBool::new(false));
    let worker = spawn_server(
        app,
        socket,
        worker_stop.clone(),
        session_key.clone(),
        bitrate,
    )?;

    *session = Some(StreamSession {
        stop: worker_stop,
        worker,
    });

    Ok(SessionInfo {
        address,
        session_key,
        bitrate,
    })
}

#[tauri::command]
fn stop_stream(state: State<'_, AppState>) -> Result<(), String> {
    let session = state
        .session
        .lock()
        .map_err(|_| "Stream state is unavailable.".to_string())?
        .take();

    if let Some(session) = session {
        session.stop.store(true, Ordering::Relaxed);
        session
            .worker
            .join()
            .map_err(|_| "The stream service stopped unexpectedly.".to_string())?;
    }
    Ok(())
}

pub fn run() {
    tauri::Builder::default()
        .manage(AppState::default())
        .invoke_handler(tauri::generate_handler![
            get_startup_info,
            start_stream,
            stop_stream
        ])
        .run(tauri::generate_context!())
        .expect("error while running Stream App");
}

fn local_network_address() -> Result<IpAddr, String> {
    let route_probe = UdpSocket::bind(("0.0.0.0", 0))
        .map_err(|error| format!("Could not inspect your network: {error}"))?;
    route_probe
        .connect(("192.0.2.1", 9))
        .map_err(|error| format!("Could not find a local network: {error}"))?;
    let address = route_probe
        .local_addr()
        .map_err(|error| format!("Could not read your network address: {error}"))?
        .ip();
    if address.is_loopback() || address.is_unspecified() {
        return Err("Connect this PC to Wi-Fi or Ethernet, then try again.".to_string());
    }
    Ok(address)
}

fn create_session_key() -> String {
    let mut bytes = [0_u8; 16];
    rand::thread_rng().fill_bytes(&mut bytes);
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

fn is_supported_bitrate(bitrate: u32) -> bool {
    matches!(bitrate, 48_000 | 96_000 | 160_000)
}

fn parse_authorized_control(payload: &[u8], session_key: &str) -> Option<ControlMessage> {
    let message = serde_json::from_slice::<ControlMessage>(payload).ok()?;
    if message.protocol != "airwave/1" || message.token != session_key {
        return None;
    }
    Some(message)
}

fn spawn_server(
    app: AppHandle,
    socket: UdpSocket,
    stop: Arc<AtomicBool>,
    session_key: String,
    bitrate: u32,
) -> Result<JoinHandle<()>, String> {
    thread::Builder::new()
        .name("airwave-udp-control".to_string())
        .spawn(move || {
            emit_status(&app, "waiting", None);
            serve_connections(app, socket, stop, session_key, bitrate);
        })
        .map_err(|error| format!("Could not start the stream service: {error}"))
}

fn serve_connections(
    app: AppHandle,
    socket: UdpSocket,
    stop: Arc<AtomicBool>,
    session_key: String,
    bitrate: u32,
) {
    let mut receiver: Option<SocketAddr> = None;
    let mut last_seen = Instant::now();
    let mut capture_stop: Option<Arc<AtomicBool>> = None;
    let mut capture_worker: Option<JoinHandle<Result<(), String>>> = None;
    let mut session_id = [0_u8; 16];
    let mut packet = [0_u8; 1500];

    while !stop.load(Ordering::Relaxed) {
        match socket.recv_from(&mut packet) {
            Ok((length, peer)) => {
                let Some(message) = parse_authorized_control(&packet[..length], &session_key)
                else {
                    continue;
                };

                if message.kind == "hello" && receiver.is_none() {
                    rand::thread_rng().fill_bytes(&mut session_id);
                    let welcome = WelcomeMessage {
                        kind: "welcome",
                        protocol: "airwave/1",
                        codec: "opus",
                        sample_rate: SAMPLE_RATE,
                        channels: CHANNELS as u8,
                        frame_duration_ms: 20,
                        bitrate_bps: bitrate,
                        fec: true,
                        packet_loss_target_percent: 5,
                        stream_port: PORT,
                        session_id: encode_hex(&session_id),
                    };
                    if let Ok(response) = serde_json::to_vec(&welcome) {
                        if let Err(error) = socket.send_to(&response, peer) {
                            emit_status(&app, "error", Some(error.to_string()));
                            continue;
                        }
                    }

                    let Ok(audio_socket) = socket.try_clone() else {
                        emit_status(
                            &app,
                            "error",
                            Some("Could not open the audio stream socket.".to_string()),
                        );
                        continue;
                    };
                    let app_for_capture = app.clone();
                    let session_stop = Arc::new(AtomicBool::new(false));
                    let thread_stop = session_stop.clone();
                    let worker_session_id = session_id;
                    match thread::Builder::new()
                        .name("airwave-wasapi-opus".to_string())
                        .spawn(move || {
                            let result = capture_and_stream(
                                audio_socket,
                                peer,
                                bitrate,
                                worker_session_id,
                                thread_stop.clone(),
                                app_for_capture.clone(),
                            );
                            if let Err(error) = &result {
                                if !thread_stop.load(Ordering::Relaxed) {
                                    emit_status(&app_for_capture, "error", Some(error.clone()));
                                }
                            }
                            result
                        }) {
                        Ok(worker) => {
                            receiver = Some(peer);
                            last_seen = Instant::now();
                            capture_stop = Some(session_stop);
                            capture_worker = Some(worker);
                            emit_status(&app, "connected", None);
                        }
                        Err(error) => emit_status(
                            &app,
                            "error",
                            Some(format!("Could not start audio capture: {error}")),
                        ),
                    }
                } else if receiver == Some(peer)
                    && (message.kind == "ping" || message.kind == "hello")
                {
                    last_seen = Instant::now();
                }
            }
            Err(error)
                if matches!(
                    error.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) => {}
            Err(error) => {
                emit_status(&app, "error", Some(error.to_string()));
                break;
            }
        }

        if receiver.is_some() && last_seen.elapsed() > HEARTBEAT_TIMEOUT {
            stop_capture(&mut capture_stop, &mut capture_worker);
            receiver = None;
            emit_status(&app, "waiting", None);
        } else if capture_worker.as_ref().is_some_and(JoinHandle::is_finished) {
            let result = capture_worker.take().and_then(|worker| worker.join().ok());
            capture_stop = None;
            receiver = None;
            if let Some(Err(error)) = result {
                emit_status(&app, "error", Some(error));
            } else {
                emit_status(&app, "waiting", None);
            }
        }
    }

    stop_capture(&mut capture_stop, &mut capture_worker);
    emit_status(&app, "stopped", None);
}

fn stop_capture(
    stop: &mut Option<Arc<AtomicBool>>,
    worker: &mut Option<JoinHandle<Result<(), String>>>,
) {
    if let Some(stop) = stop.take() {
        stop.store(true, Ordering::Relaxed);
    }
    if let Some(worker) = worker.take() {
        let _ = worker.join();
    }
}

fn capture_and_stream(
    socket: UdpSocket,
    receiver: SocketAddr,
    bitrate: u32,
    session_id: [u8; 16],
    stop: Arc<AtomicBool>,
    app: AppHandle,
) -> Result<(), String> {
    windows_core::init_mta().map_err(|error| error.to_string())?;
    let enumerator = DeviceEnumerator::new().map_err(|error| error.to_string())?;
    let device = enumerator
        .get_default_device(Direction::Render)
        .map_err(|error| format!("Could not open the default playback device: {error}"))?;
    let mut audio_client = device
        .get_iaudioclient()
        .map_err(|error| error.to_string())?;
    let format = WaveFormat::new(
        32,
        32,
        SampleType::Float,
        SAMPLE_RATE as usize,
        CHANNELS,
        None,
    );
    let (_, minimum_period) = audio_client
        .get_device_period()
        .map_err(|error| error.to_string())?;
    audio_client
        .initialize_client(
            &format,
            Direction::Capture,
            StreamMode::PollingShared {
                autoconvert: true,
                buffer_duration_hns: minimum_period,
            },
            None,
        )
        .map_err(|error| format!("Could not initialize Windows audio capture: {error}"))?;

    let capture = audio_client
        .get_audiocaptureclient()
        .map_err(|error| error.to_string())?;
    let mut encoder = OpusEncoder::new(SAMPLE_RATE as i32, CHANNELS, Application::Audio)
        .map_err(|error| format!("Could not initialize the Opus encoder: {error}"))?;
    encoder.bitrate_bps = bitrate as i32;
    encoder.complexity = 5;
    encoder.use_inband_fec = true;
    encoder.packet_loss_perc = 5;

    let mut samples = vec![0_f32; FRAME_SAMPLES * CHANNELS];
    let mut pcm_bytes = vec![0_u8; FRAME_BYTES];
    let mut encoded = vec![0_u8; MAX_PACKET_BYTES];
    let mut queue = VecDeque::with_capacity(FRAME_BYTES * 4);
    let mut sequence = 0_u32;
    let mut timestamp = 0_u32;
    let mut total_packets = 0_u64;
    let mut bytes_in_window = 0_u64;
    let mut stats_clock = Instant::now();

    audio_client
        .start_stream()
        .map_err(|error| format!("Could not start Windows audio capture: {error}"))?;

    while !stop.load(Ordering::Relaxed) {
        capture
            .read_from_device_to_deque(&mut queue)
            .map_err(|error| format!("Could not read PC audio: {error}"))?;

        if queue.len() > FRAME_BYTES * 5 {
            let discard = (queue.len() - FRAME_BYTES * 2) / FRAME_BYTES * FRAME_BYTES;
            queue.drain(..discard);
        }

        while queue.len() >= FRAME_BYTES {
            for byte in &mut pcm_bytes {
                *byte = queue.pop_front().unwrap_or_default();
            }
            for (index, sample) in samples.iter_mut().enumerate() {
                let offset = index * 4;
                *sample = f32::from_le_bytes([
                    pcm_bytes[offset],
                    pcm_bytes[offset + 1],
                    pcm_bytes[offset + 2],
                    pcm_bytes[offset + 3],
                ]);
            }

            let encoded_length = encoder
                .encode(&samples, FRAME_SAMPLES, &mut encoded)
                .map_err(|error| format!("Opus could not encode a PC audio frame: {error}"))?;
            let audio_packet =
                create_audio_packet(session_id, sequence, timestamp, &encoded[..encoded_length]);
            socket
                .send_to(&audio_packet, receiver)
                .map_err(|error| format!("Could not send audio over Wi-Fi: {error}"))?;
            sequence = sequence.wrapping_add(1);
            timestamp = timestamp.wrapping_add(FRAME_SAMPLES as u32);
            total_packets += 1;
            bytes_in_window += audio_packet.len() as u64;

            if stats_clock.elapsed() >= Duration::from_secs(1) {
                let _ = app.emit(
                    "stream-stats",
                    StreamStats {
                        rate_kbps: (bytes_in_window.saturating_mul(8) / 1000) as u32,
                        packets: total_packets,
                    },
                );
                bytes_in_window = 0;
                stats_clock = Instant::now();
            }
        }

        thread::sleep(Duration::from_millis(5));
    }

    let _ = audio_client.stop_stream();
    Ok(())
}

fn create_audio_packet(
    session_id: [u8; 16],
    sequence: u32,
    timestamp: u32,
    opus_payload: &[u8],
) -> Vec<u8> {
    let mut packet = Vec::with_capacity(PACKET_HEADER_SIZE + opus_payload.len());
    packet.extend_from_slice(b"AWV1");
    packet.push(1);
    packet.push(PACKET_HEADER_SIZE as u8);
    packet.extend_from_slice(&0_u16.to_be_bytes());
    packet.extend_from_slice(&session_id);
    packet.extend_from_slice(&sequence.to_be_bytes());
    packet.extend_from_slice(&timestamp.to_be_bytes());
    packet.extend_from_slice(opus_payload);
    packet
}

fn encode_hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

fn emit_status(app: &AppHandle, state: &'static str, message: Option<String>) {
    let _ = app.emit("stream-status", StreamStatus { state, message });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn audio_packet_has_versioned_header_and_preserves_opus_payload() {
        let session_id = [7; 16];
        let payload = [0x11, 0x22, 0x33];
        let packet = create_audio_packet(session_id, 0x1020_3040, 0x5060_7080, &payload);

        assert_eq!(&packet[0..4], b"AWV1");
        assert_eq!(packet[4], 1);
        assert_eq!(packet[5], PACKET_HEADER_SIZE as u8);
        assert_eq!(&packet[8..24], &session_id);
        assert_eq!(&packet[24..28], &0x1020_3040_u32.to_be_bytes());
        assert_eq!(&packet[28..32], &0x5060_7080_u32.to_be_bytes());
        assert_eq!(&packet[32..], &payload);
    }

    #[test]
    fn hex_encoding_produces_a_stable_session_identifier() {
        assert_eq!(encode_hex(&[0x00, 0xa5, 0xff]), "00a5ff");
    }

    #[test]
    fn only_supported_quality_presets_are_accepted() {
        assert!(is_supported_bitrate(48_000));
        assert!(is_supported_bitrate(96_000));
        assert!(is_supported_bitrate(160_000));
        assert!(!is_supported_bitrate(32_000));
    }

    #[test]
    fn control_messages_require_the_protocol_and_current_session_key() {
        let hello = br#"{"type":"hello","protocol":"airwave/1","token":"secret"}"#;
        let wrong_key = br#"{"type":"hello","protocol":"airwave/1","token":"other"}"#;
        let wrong_protocol = br#"{"type":"hello","protocol":"other","token":"secret"}"#;

        assert_eq!(
            parse_authorized_control(hello, "secret").map(|message| message.kind),
            Some("hello".to_string())
        );
        assert!(parse_authorized_control(wrong_key, "secret").is_none());
        assert!(parse_authorized_control(wrong_protocol, "secret").is_none());
    }
}
