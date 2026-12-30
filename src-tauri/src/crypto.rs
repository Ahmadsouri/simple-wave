use aes_gcm::aead::{Aead, Payload};
use aes_gcm::{Aes256Gcm, KeyInit, Nonce};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use p256::ecdh::EphemeralSecret;
use p256::elliptic_curve::sec1::ToEncodedPoint;
use p256::PublicKey;
use rand::rngs::OsRng;
use rand::RngCore;
use sha2::Sha256;

use crate::PACKET_HEADER_SIZE;

type HmacSha256 = Hmac<Sha256>;
const PROTOCOL: &str = "airwave/2";

pub(crate) struct ServerPairing {
    pub(crate) public_key: String,
    pub(crate) stream_key: [u8; 32],
}

pub(crate) fn create_server_pairing(
    client_public_key: &str,
    session_id: &[u8; 16],
) -> Result<ServerPairing, String> {
    let client_public_key = decode_hex(client_public_key)
        .ok_or_else(|| "The phone sent an invalid pairing key.".to_string())?;
    let client_public_key = PublicKey::from_sec1_bytes(&client_public_key)
        .map_err(|_| "The phone sent an invalid pairing key.".to_string())?;
    let server_secret = EphemeralSecret::random(&mut OsRng);
    let server_public_key = server_secret.public_key().to_encoded_point(false);
    let shared_secret = server_secret.diffie_hellman(&client_public_key);
    let stream_key = derive_stream_key(shared_secret.raw_secret_bytes().as_ref(), session_id)?;
    Ok(ServerPairing {
        public_key: encode_hex(server_public_key.as_bytes()),
        stream_key,
    })
}

#[cfg(test)]
pub(crate) fn token_pair_proof(
    token: &str,
    client_public_key: &str,
    client_nonce: &str,
) -> Option<String> {
    let token = decode_hex(token)?;
    Some(encode_hex(&mac(
        &token,
        format!("{PROTOCOL}|pair|{client_public_key}|{client_nonce}").as_bytes(),
    )))
}

pub(crate) fn verify_token_pair_proof(
    token: &str,
    client_public_key: &str,
    client_nonce: &str,
    proof: &str,
) -> bool {
    let Some(token) = decode_hex(token) else {
        return false;
    };
    verify_mac(
        &token,
        format!("{PROTOCOL}|pair|{client_public_key}|{client_nonce}").as_bytes(),
        proof,
    )
}

pub(crate) fn pairing_response_auth(
    stream_key: &[u8; 32],
    session_id: &str,
    client_nonce: &str,
    server_public_key: &str,
) -> String {
    encode_hex(&mac(
        stream_key,
        format!("{PROTOCOL}|paired|{session_id}|{client_nonce}|{server_public_key}").as_bytes(),
    ))
}

pub(crate) fn token_pairing_response_auth(
    token: &str,
    session_id: &str,
    client_nonce: &str,
    server_public_key: &str,
) -> Option<String> {
    let token = decode_hex(token)?;
    Some(encode_hex(&mac(
        &token,
        format!("{PROTOCOL}|paired-token|{session_id}|{client_nonce}|{server_public_key}")
            .as_bytes(),
    )))
}

#[cfg(test)]
pub(crate) fn verify_token_pairing_response_auth(
    token: &str,
    session_id: &str,
    client_nonce: &str,
    server_public_key: &str,
    auth: &str,
) -> bool {
    let Some(token) = decode_hex(token) else {
        return false;
    };
    verify_mac(
        &token,
        format!("{PROTOCOL}|paired-token|{session_id}|{client_nonce}|{server_public_key}")
            .as_bytes(),
        auth,
    )
}

pub(crate) fn control_auth(stream_key: &[u8; 32], kind: &str, session_id: &str) -> String {
    encode_hex(&mac(
        stream_key,
        format!("{PROTOCOL}|{kind}|{session_id}").as_bytes(),
    ))
}

pub(crate) fn verify_control_auth(
    stream_key: &[u8; 32],
    kind: &str,
    session_id: &str,
    auth: &str,
) -> bool {
    verify_mac(
        stream_key,
        format!("{PROTOCOL}|{kind}|{session_id}").as_bytes(),
        auth,
    )
}

pub(crate) fn encrypt_control_message(
    stream_key: &[u8; 32],
    message: &[u8],
) -> Result<Vec<u8>, String> {
    let cipher = Aes256Gcm::new_from_slice(stream_key)
        .map_err(|_| "Could not initialize control encryption.".to_string())?;
    let mut nonce = [0; 12];
    rand::thread_rng().fill_bytes(&mut nonce);
    let ciphertext = cipher
        .encrypt(
            &Nonce::from(nonce),
            Payload {
                msg: message,
                aad: b"airwave/2|control",
            },
        )
        .map_err(|_| "Could not encrypt a control message.".to_string())?;
    Ok(serde_json::json!({
        "type": "secure",
        "protocol": PROTOCOL,
        "controlNonce": encode_hex(&nonce),
        "ciphertext": encode_hex(&ciphertext),
    })
    .to_string()
    .into_bytes())
}

pub(crate) fn decrypt_control_message(
    stream_key: &[u8; 32],
    nonce_hex: &str,
    ciphertext_hex: &str,
) -> Option<Vec<u8>> {
    let nonce: [u8; 12] = decode_hex(nonce_hex)?.try_into().ok()?;
    let ciphertext = decode_hex(ciphertext_hex)?;
    let cipher = Aes256Gcm::new_from_slice(stream_key).ok()?;
    cipher
        .decrypt(
            &Nonce::from(nonce),
            Payload {
                msg: &ciphertext,
                aad: b"airwave/2|control",
            },
        )
        .ok()
}

pub(crate) fn encrypt_audio_packet(
    stream_key: &[u8; 32],
    session_id: &[u8; 16],
    sequence: u32,
    timestamp: u32,
    opus_payload: &[u8],
) -> Result<Vec<u8>, String> {
    let mut header = Vec::with_capacity(PACKET_HEADER_SIZE);
    header.extend_from_slice(b"AWV2");
    header.push(2);
    header.push(PACKET_HEADER_SIZE as u8);
    header.extend_from_slice(&0_u16.to_be_bytes());
    header.extend_from_slice(session_id);
    header.extend_from_slice(&sequence.to_be_bytes());
    header.extend_from_slice(&timestamp.to_be_bytes());

    let cipher = Aes256Gcm::new_from_slice(stream_key)
        .map_err(|_| "Could not initialize stream encryption.".to_string())?;
    let nonce = packet_nonce(session_id, sequence);
    let ciphertext = cipher
        .encrypt(
            &Nonce::from(nonce),
            Payload {
                msg: opus_payload,
                aad: &header,
            },
        )
        .map_err(|_| "Could not encrypt an audio packet.".to_string())?;
    header.extend_from_slice(&ciphertext);
    Ok(header)
}

#[cfg(test)]
pub(crate) fn decrypt_audio_packet(
    stream_key: &[u8; 32],
    session_id: &[u8; 16],
    sequence: u32,
    packet: &[u8],
) -> Option<Vec<u8>> {
    if packet.len() <= PACKET_HEADER_SIZE + 16 || &packet[..4] != b"AWV2" {
        return None;
    }
    let cipher = Aes256Gcm::new_from_slice(stream_key).ok()?;
    let nonce = packet_nonce(session_id, sequence);
    cipher
        .decrypt(
            &Nonce::from(nonce),
            Payload {
                msg: &packet[PACKET_HEADER_SIZE..],
                aad: &packet[..PACKET_HEADER_SIZE],
            },
        )
        .ok()
}

fn derive_stream_key(shared_secret: &[u8], session_id: &[u8; 16]) -> Result<[u8; 32], String> {
    let hkdf = Hkdf::<Sha256>::new(Some(session_id), shared_secret);
    let mut key = [0; 32];
    hkdf.expand(b"airwave/2 audio and control", &mut key)
        .map_err(|_| "Could not derive the stream encryption key.".to_string())?;
    Ok(key)
}

fn packet_nonce(session_id: &[u8; 16], sequence: u32) -> [u8; 12] {
    let mut nonce = [0; 12];
    nonce[..8].copy_from_slice(&session_id[..8]);
    nonce[8..].copy_from_slice(&sequence.to_be_bytes());
    nonce
}

fn mac(key: &[u8], message: &[u8]) -> [u8; 32] {
    let mut mac = <HmacSha256 as Mac>::new_from_slice(key).expect("HMAC accepts any key size");
    mac.update(message);
    mac.finalize().into_bytes().into()
}

fn verify_mac(key: &[u8], message: &[u8], expected: &str) -> bool {
    let Some(expected) = decode_hex(expected) else {
        return false;
    };
    let Ok(mut mac) = <HmacSha256 as Mac>::new_from_slice(key) else {
        return false;
    };
    mac.update(message);
    mac.verify_slice(&expected).is_ok()
}

fn decode_hex(value: &str) -> Option<Vec<u8>> {
    if value.len() % 2 != 0 {
        return None;
    }
    (0..value.len())
        .step_by(2)
        .map(|index| u8::from_str_radix(&value[index..index + 2], 16).ok())
        .collect()
}

fn encode_hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ephemeral_p256_keys_derive_matching_stream_keys() {
        let client_secret = EphemeralSecret::random(&mut OsRng);
        let client_public = client_secret.public_key().to_encoded_point(false);
        let session_id = [7; 16];
        let server = create_server_pairing(&encode_hex(client_public.as_bytes()), &session_id)
            .expect("valid client key");
        let server_public =
            PublicKey::from_sec1_bytes(&decode_hex(&server.public_key).unwrap()).unwrap();
        let client_shared = client_secret.diffie_hellman(&server_public);
        let client_key =
            derive_stream_key(client_shared.raw_secret_bytes().as_ref(), &session_id).unwrap();

        assert_eq!(server.stream_key, client_key);
        assert_ne!(
            server.stream_key,
            derive_stream_key(client_shared.raw_secret_bytes().as_ref(), &[8; 16]).unwrap()
        );
    }

    #[test]
    fn qr_token_is_proven_without_sending_the_token() {
        let proof = token_pair_proof("00112233445566778899aabbccddeeff", "pub", "nonce")
            .expect("valid key");

        assert!(verify_token_pair_proof(
            "00112233445566778899aabbccddeeff",
            "pub",
            "nonce",
            &proof
        ));
        assert!(!verify_token_pair_proof(
            "00112233445566778899aabbccddeeff",
            "pub",
            "other",
            &proof
        ));
    }

    #[test]
    fn qr_pairing_authenticates_the_pc_response() {
        let token = "00112233445566778899aabbccddeeff";
        let session_id = "0102030405060708090a0b0c0d0e0f10";
        let client_nonce = "101112131415161718191a1b1c1d1e1f";
        let server_public_key = "04abcd";
        let auth = token_pairing_response_auth(token, session_id, client_nonce, server_public_key)
            .unwrap();

        assert!(verify_token_pairing_response_auth(
            token,
            session_id,
            client_nonce,
            server_public_key,
            &auth
        ));
        assert!(!verify_token_pairing_response_auth(
            token,
            session_id,
            client_nonce,
            "04ffff",
            &auth
        ));
    }

    #[test]
    fn encrypted_control_messages_reject_modified_ciphertext() {
        let key = [7; 32];
        let plaintext = br#"{"type":"hello","protocol":"airwave/2"}"#;
        let envelope = encrypt_control_message(&key, plaintext).unwrap();
        let envelope: serde_json::Value = serde_json::from_slice(&envelope).unwrap();
        let nonce = envelope["controlNonce"].as_str().unwrap();
        let ciphertext = envelope["ciphertext"].as_str().unwrap();

        assert_eq!(
            decrypt_control_message(&key, nonce, ciphertext),
            Some(plaintext.to_vec())
        );
        let mut changed = decode_hex(ciphertext).unwrap();
        *changed.last_mut().unwrap() ^= 1;
        assert_eq!(
            decrypt_control_message(&key, nonce, &encode_hex(&changed)),
            None
        );
    }

    #[test]
    fn control_cipher_matches_the_android_aes_gcm_vector() {
        let plaintext = br#"{"type":"hello","protocol":"airwave/2"}"#;
        let nonce = "000102030405060708090a0b";
        let ciphertext = concat!(
            "63a39d096d6cfb7355da80f08e374ed6c34cc4e16c0d145e7aec5998efbe1f72",
            "bf1923cda5ed4c30c0c354106c36fead553300f828fdac"
        );

        assert_eq!(
            decrypt_control_message(&[7; 32], nonce, ciphertext),
            Some(plaintext.to_vec())
        );
    }

    #[test]
    fn control_authentication_rejects_tampering() {
        let key = [3; 32];
        let auth = control_auth(&key, "hello", "session");

        assert!(verify_control_auth(&key, "hello", "session", &auth));
        assert!(!verify_control_auth(&key, "ping", "session", &auth));
        assert!(!verify_control_auth(&key, "hello", "other", &auth));
    }

    #[test]
    fn encrypted_audio_authenticates_header_and_payload() {
        let key = [9; 32];
        let session_id = [5; 16];
        let payload = [0x21, 0x32, 0x43];
        let packet =
            encrypt_audio_packet(&key, &session_id, 17, 960, &payload).expect("encrypt packet");

        assert_eq!(
            decrypt_audio_packet(&key, &session_id, 17, &packet),
            Some(payload.to_vec())
        );
        let mut changed_header = packet.clone();
        changed_header[28] ^= 1;
        assert_eq!(
            decrypt_audio_packet(&key, &session_id, 17, &changed_header),
            None
        );
        let mut changed_payload = packet;
        *changed_payload.last_mut().unwrap() ^= 1;
        assert_eq!(
            decrypt_audio_packet(&key, &session_id, 17, &changed_payload),
            None
        );
    }
}
