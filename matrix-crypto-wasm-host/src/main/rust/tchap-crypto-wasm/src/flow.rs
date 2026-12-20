//! Flux E2EE de `matrix-sdk-crypto`, calqué sur le crate `matrix-sdk-crypto-ffi` (qui sert de référence), exposé en JSON.
//!
//! Les requêtes sortantes sont rendues PRÊTES À ENVOYER (`method`, `path`, `body`) : l'hôte n'a ni chemin ni corps à
//! construire. Le jeton d'accès n'est jamais vu ici : c'est l'hôte qui l'ajoute.

use std::collections::{BTreeMap, BTreeSet};
use std::fmt::Display;
use std::ops::Deref;
use std::time::Duration;

use futures_executor::block_on;
use matrix_sdk_common::deserialized_responses::AlgorithmInfo;
use matrix_sdk_crypto::{
    CollectStrategy, DecryptionSettings, EncryptionSettings, EncryptionSyncChanges, MegolmError, OlmMachine,
    TrustRequirement,
    types::requests::{AnyIncomingResponse, AnyOutgoingRequest, OutgoingRequest, ToDeviceRequest},
};
use ruma::{
    DeviceKeyAlgorithm, OneTimeKeyAlgorithm, OwnedDeviceId, OwnedTransactionId, OwnedUserId, RoomId, UInt, UserId,
    api::{
        IncomingResponseExt as _,
        client::{
            keys::{
                claim_keys::v3::{Request as KeysClaimRequest, Response as KeysClaimResponse},
                get_keys::v3::Response as KeysQueryResponse,
                upload_keys::v3::Response as KeysUploadResponse,
                upload_signatures::v3::Response as SignatureUploadResponse,
            },
            message::send_message_event::v3::Response as RoomMessageResponse,
            sync::sync_events::DeviceLists,
            to_device::send_event_to_device::v3::Response as ToDeviceResponse,
        },
    },
    events::{AnyMessageLikeEventContent, AnyToDeviceEvent, MessageLikeEventContent as _},
    serde::Raw,
};
use serde::Deserialize;
use serde_json::{Value, json};

use base64::{Engine as _, engine::general_purpose::STANDARD};
use matrix_sdk_crypto::{
    Account, OlmMachineBuilder,
    olm::{InboundGroupSession, PickledAccount, PickledInboundGroupSession, PickledSession, Session},
};
use matrix_sdk_store_encryption::StoreCipher;

use crate::store::{ACCOUNT_KEY, CIPHER_KEY, GROUP_SESSION_PREFIX, PersistentStore, SESSION_PREFIX, StoreOp, push_op};
use crate::{OpErr, set_machine, with_machine};

const API: &str = "/_matrix/client/v3";

fn err(e: impl Display) -> OpErr {
    OpErr::from(e.to_string())
}

fn parse<T: for<'de> Deserialize<'de>>(req: &str) -> Result<T, OpErr> {
    serde_json::from_str(req).map_err(|e| OpErr::new("invalid_request", format!("requête JSON invalide: {e}")))
}

fn users(list: &[String]) -> Vec<OwnedUserId> {
    list.iter().filter_map(|u| UserId::parse(u).ok()).collect()
}

fn room_id(s: &str) -> Result<ruma::OwnedRoomId, OpErr> {
    RoomId::parse(s).map_err(|e| OpErr::new("invalid_room_id", e.to_string()))
}

/// Encodage pourcent d'un segment de chemin (tout sauf les caractères non réservés).
fn pct(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' => out.push(b as char),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

// ---------------------------------------------------------------- machine

/// Ce que `machine_new` a relu du magasin de l'hôte.
#[derive(Default)]
struct Restored {
    account: bool,
    sessions: usize,
    group_sessions: usize,
    /// Éléments illisibles, ignorés (sessions seulement : un compte illisible fait échouer le démarrage).
    skipped: usize,
}

/// Crée la machine. Avec `store_key` (32 octets, base64), l'état durable est relu de `state` (contenu du magasin de
/// l'hôte : clé -> valeur en base64) et tout changement ultérieur est consigné dans `store_ops` (voir `store.rs`).
/// Sans `store_key`, l'état reste en mémoire.
pub fn machine_new(req: &str) -> Result<Value, OpErr> {
    #[derive(Deserialize)]
    struct R {
        user_id: String,
        device_id: String,
        #[serde(default)]
        store_key: Option<String>,
        #[serde(default)]
        state: BTreeMap<String, String>,
    }
    let r: R = parse(req)?;
    let user_id = UserId::parse(&r.user_id).map_err(|e| OpErr::new("invalid_user_id", e.to_string()))?;
    let device_id = OwnedDeviceId::from(r.device_id);

    let Some(store_key) = r.store_key else {
        set_machine(block_on(OlmMachine::new(&user_id, &device_id)));
        return Ok(json!({ "created": true, "persistent": false }));
    };
    let key = STANDARD
        .decode(store_key.as_bytes())
        .map_err(|_| OpErr::new("invalid_store_key", "la clé de l'état n'est pas en base64"))?;
    if key.len() != 32 {
        return Err(OpErr::new("invalid_store_key", format!("la clé de l'état fait {} octets au lieu de 32", key.len())));
    }

    let (store, restored) = open_store(&key, &r.state, &user_id, &device_id)?;
    let machine = block_on(OlmMachineBuilder::new(&user_id, &device_id).with_crypto_store(store).build())
        .map_err(|e| OpErr::new("store_error", e.to_string()))?;
    set_machine(machine);
    Ok(json!({
        "created": !restored.account,
        "persistent": true,
        "restored": {
            "account": restored.account,
            "sessions": restored.sessions,
            "group_sessions": restored.group_sessions,
            "skipped": restored.skipped,
        },
    }))
}

fn b64(value: &str, what: &str) -> Result<Vec<u8>, OpErr> {
    STANDARD.decode(value.as_bytes()).map_err(|_| OpErr::new("state_corrupt", format!("{what} : base64 invalide")))
}

/// Ouvre le store : relit le chiffre, le compte, les sessions. Un état dont la clé est mauvaise, ou qui appartient à un
/// autre appareil, est REFUSÉ : repartir d'une identité neuve pour le même appareil ferait échouer la publication des
/// clés et ferait perdre les clés de salon.
fn open_store(
    key: &[u8],
    state: &BTreeMap<String, String>,
    user_id: &UserId,
    device_id: &ruma::DeviceId,
) -> Result<(PersistentStore, Restored), OpErr> {
    let cipher = match state.get(CIPHER_KEY) {
        Some(encoded) => StoreCipher::import_with_key(key, &b64(encoded, CIPHER_KEY)?).map_err(|_| {
            OpErr::new("state_unreadable", "clé de l'état incorrecte, ou état corrompu : il n'a pas été modifié")
        })?,
        None if state.is_empty() => {
            let cipher = StoreCipher::new().map_err(err)?;
            let exported = cipher.export_with_key(key).map_err(err)?;
            push_op(StoreOp::Put { key: CIPHER_KEY.to_owned(), value: exported });
            cipher
        }
        None => {
            return Err(OpErr::new(
                "state_unreadable",
                "l'état contient des données mais pas son chiffre : refus de repartir d'une identité neuve",
            ));
        }
    };
    let store = PersistentStore::new(Some(cipher));
    let mut restored = Restored::default();

    let Some(account_value) = state.get(ACCOUNT_KEY) else {
        // Chiffre sans compte : arrêt entre deux écritures du tout premier démarrage. Rien à reprendre.
        return Ok((store, restored));
    };
    let pickled: PickledAccount = store
        .open(&b64(account_value, ACCOUNT_KEY)?)
        .map_err(|e| OpErr::new("state_corrupt", format!("compte illisible : {e}")))?;
    if pickled.user_id.as_str() != user_id.as_str() || pickled.device_id.as_str() != device_id.as_str() {
        return Err(OpErr::new(
            "identity_mismatch",
            format!(
                "l'état conservé appartient à {}/{}, pas à {}/{}",
                pickled.user_id, pickled.device_id, user_id, device_id
            ),
        ));
    }
    let account = Account::from_pickle(pickled)
        .map_err(|e| OpErr::new("state_corrupt", format!("compte illisible : {e}")))?;
    let device_keys = account.device_keys();

    let mut sessions = Vec::new();
    let mut group_sessions = Vec::new();
    for (name, value) in state {
        if name.starts_with(SESSION_PREFIX) {
            let parsed = b64(value, name).and_then(|bytes| {
                let pickle =
                    store.open::<PickledSession>(&bytes).map_err(|e| OpErr::new("state_corrupt", e))?;
                Session::from_pickle(device_keys.clone(), pickle)
                    .map_err(|e| OpErr::new("state_corrupt", e.to_string()))
            });
            match parsed {
                Ok(session) => sessions.push(session),
                Err(_) => restored.skipped += 1,
            }
        } else if name.starts_with(GROUP_SESSION_PREFIX) {
            let parsed = b64(value, name).and_then(|bytes| {
                let pickle = store
                    .open::<PickledInboundGroupSession>(&bytes)
                    .map_err(|e| OpErr::new("state_corrupt", e))?;
                InboundGroupSession::from_pickle(pickle).map_err(|e| OpErr::new("state_corrupt", e.to_string()))
            });
            match parsed {
                Ok(session) => group_sessions.push(session),
                Err(_) => restored.skipped += 1,
            }
        }
    }
    restored.account = true;
    restored.sessions = sessions.len();
    restored.group_sessions = group_sessions.len();
    block_on(store.restore(account, sessions, group_sessions)).map_err(|e| OpErr::new("store_error", e.to_string()))?;
    Ok((store, restored))
}

pub fn identity_keys() -> Result<Value, OpErr> {
    with_machine(|m| {
        let keys = m.identity_keys();
        Ok(json!({ "ed25519": keys.ed25519.to_base64(), "curve25519": keys.curve25519.to_base64() }))
    })
}

// ---------------------------------------------------------------- requêtes sortantes

fn req_json(id: &str, kind: &str, method: &str, path: String, body: Value) -> Value {
    json!({ "request_id": id, "kind": kind, "method": method, "path": path, "body": body })
}

fn to_device_json(t: &ToDeviceRequest) -> Value {
    let id = t.txn_id.to_string();
    req_json(
        &id,
        "to_device",
        "PUT",
        format!("{API}/sendToDevice/{}/{}", pct(&t.event_type.to_string()), pct(&id)),
        json!({ "messages": t.messages }),
    )
}

fn keys_claim_json(id: &str, c: &KeysClaimRequest) -> Value {
    req_json(id, "keys_claim", "POST", format!("{API}/keys/claim"), json!({ "one_time_keys": c.one_time_keys }))
}

fn request_json(r: &OutgoingRequest) -> Value {
    let id = r.request_id().to_string();
    match r.request() {
        AnyOutgoingRequest::KeysUpload(u) => req_json(
            &id,
            "keys_upload",
            "POST",
            format!("{API}/keys/upload"),
            json!({ "device_keys": u.device_keys, "one_time_keys": u.one_time_keys, "fallback_keys": u.fallback_keys }),
        ),
        AnyOutgoingRequest::KeysQuery(k) => {
            req_json(&id, "keys_query", "POST", format!("{API}/keys/query"), json!({ "device_keys": k.device_keys }))
        }
        AnyOutgoingRequest::KeysClaim(c) => keys_claim_json(&id, c),
        AnyOutgoingRequest::ToDeviceRequest(t) => to_device_json(t),
        AnyOutgoingRequest::SignatureUpload(s) => {
            req_json(&id, "signature_upload", "POST", format!("{API}/keys/signatures/upload"), json!(s.signed_keys))
        }
        AnyOutgoingRequest::RoomMessage(m) => req_json(
            &id,
            "room_message",
            "PUT",
            format!(
                "{API}/rooms/{}/send/{}/{}",
                pct(m.room_id.as_str()),
                pct(&m.content.event_type().to_string()),
                pct(&id)
            ),
            serde_json::to_value(&m.content).unwrap_or(Value::Null),
        ),
    }
}

pub fn outgoing_requests() -> Result<Value, OpErr> {
    let reqs = with_machine(|m| block_on(m.outgoing_requests()).map_err(err))?;
    Ok(json!({ "requests": reqs.iter().map(request_json).collect::<Vec<_>>() }))
}

enum Owned {
    KeysClaim(KeysClaimResponse),
    KeysQuery(KeysQueryResponse),
    KeysUpload(KeysUploadResponse),
    ToDevice(ToDeviceResponse),
    SignatureUpload(SignatureUploadResponse),
    RoomMessage(RoomMessageResponse),
}

impl<'a> From<&'a Owned> for AnyIncomingResponse<'a> {
    fn from(r: &'a Owned) -> Self {
        match r {
            Owned::KeysClaim(r) => AnyIncomingResponse::KeysClaim(r),
            Owned::KeysQuery(r) => AnyIncomingResponse::KeysQuery(r),
            Owned::KeysUpload(r) => AnyIncomingResponse::KeysUpload(r),
            Owned::ToDevice(r) => AnyIncomingResponse::ToDevice(r),
            Owned::SignatureUpload(r) => AnyIncomingResponse::SignatureUpload(r),
            Owned::RoomMessage(r) => AnyIncomingResponse::RoomMessage(r),
        }
    }
}

/// À appeler avec le corps de la réponse HTTP RÉUSSIE d'une requête rendue par `outgoing_requests` (ou d'une des
/// opérations `get_missing_sessions` / `share_room_key`). En cas d'échec HTTP, ne pas l'appeler : la requête sera rendue de nouveau.
pub fn mark_request_as_sent(req: &str) -> Result<Value, OpErr> {
    #[derive(Deserialize)]
    struct R {
        request_id: String,
        kind: String,
        response: String,
    }
    let r: R = parse(req)?;
    let http_response = http::Response::builder().status(200).body(r.response.as_bytes()).map_err(err)?;
    let owned = match r.kind.as_str() {
        "keys_upload" => KeysUploadResponse::try_from_http_response(http_response).map(Owned::KeysUpload),
        "keys_query" => KeysQueryResponse::try_from_http_response(http_response).map(Owned::KeysQuery),
        "keys_claim" => KeysClaimResponse::try_from_http_response(http_response).map(Owned::KeysClaim),
        "to_device" => ToDeviceResponse::try_from_http_response(http_response).map(Owned::ToDevice),
        "signature_upload" => {
            SignatureUploadResponse::try_from_http_response(http_response).map(Owned::SignatureUpload)
        }
        "room_message" => RoomMessageResponse::try_from_http_response(http_response).map(Owned::RoomMessage),
        other => return Err(OpErr::new("invalid_request", format!("type de requête inconnu: {other}"))),
    }
    .map_err(|e| OpErr::new("invalid_response", e.to_string()))?;
    let id: OwnedTransactionId = r.request_id.into();
    with_machine(|m| block_on(m.mark_request_as_sent(&id, &owned)).map_err(err))?;
    Ok(json!({ "marked": true }))
}

// ---------------------------------------------------------------- /sync

/// Traite la partie E2EE d'une réponse `/sync` (JSON brut sous la clé `sync`) : événements to-device, listes d'appareils,
/// compteurs de clés. Rend les événements to-device traités et, pour l'hôte, les salons dont le chiffrement ou la liste
/// des membres a changé dans ce `/sync`.
pub fn receive_sync(req: &str) -> Result<Value, OpErr> {
    #[derive(Deserialize)]
    struct R {
        sync: Value,
    }
    let R { sync } = parse(req)?;

    let events_json = serde_json::to_string(sync.pointer("/to_device/events").unwrap_or(&json!([]))).map_err(err)?;
    let to_device_events: Vec<Raw<AnyToDeviceEvent>> = serde_json::from_str(&events_json)
        .map_err(|e| OpErr::new("invalid_request", format!("to_device.events invalide: {e}")))?;

    let device_lists: DeviceLists = match sync.get("device_lists") {
        Some(v) if !v.is_null() => serde_json::from_value(v.clone())
            .map_err(|e| OpErr::new("invalid_request", format!("device_lists invalide: {e}")))?,
        _ => DeviceLists::new(),
    };

    let mut key_counts: BTreeMap<OneTimeKeyAlgorithm, UInt> = BTreeMap::new();
    if let Some(obj) = sync.get("device_one_time_keys_count").and_then(Value::as_object) {
        for (k, v) in obj {
            let n = v.as_i64().unwrap_or(0).clamp(0, i32::MAX as i64) as u64;
            key_counts.insert(OneTimeKeyAlgorithm::from(k.clone()), UInt::new(n).unwrap_or(UInt::MIN));
        }
    }
    let unused_fallback: Option<Vec<OneTimeKeyAlgorithm>> =
        sync.get("device_unused_fallback_key_types").and_then(Value::as_array).map(|a| {
            a.iter().filter_map(Value::as_str).map(|s| OneTimeKeyAlgorithm::from(s.to_owned())).collect()
        });
    let next_batch = sync.get("next_batch").and_then(Value::as_str).map(str::to_owned);

    let settings = DecryptionSettings { sender_device_trust_requirement: TrustRequirement::Untrusted };
    let (processed, room_key_infos) = with_machine(|m| {
        block_on(m.receive_sync_changes(
            EncryptionSyncChanges {
                to_device_events,
                changed_devices: &device_lists,
                one_time_keys_counts: &key_counts,
                unused_fallback_keys: unused_fallback.as_deref(),
                next_batch_token: next_batch,
            },
            &settings,
        ))
        .map_err(err)
    })?;

    let events: Vec<Value> = processed
        .iter()
        .map(|e| serde_json::from_str::<Value>(e.to_raw().json().get()).unwrap_or(Value::Null))
        .collect();

    // Salons dont le chiffrement a été activé / dont les membres ont changé dans ce /sync.
    let mut encrypted_rooms = BTreeSet::new();
    let mut member_rooms = BTreeSet::new();
    if let Some(join) = sync.pointer("/rooms/join").and_then(Value::as_object) {
        for (room, data) in join {
            for section in ["/state/events", "/timeline/events"] {
                if let Some(arr) = data.pointer(section).and_then(Value::as_array) {
                    for ev in arr {
                        match ev.get("type").and_then(Value::as_str) {
                            Some("m.room.encryption") => {
                                encrypted_rooms.insert(room.clone());
                            }
                            Some("m.room.member") => {
                                member_rooms.insert(room.clone());
                            }
                            _ => {}
                        }
                    }
                }
            }
        }
    }

    Ok(json!({
        "to_device_events": events,
        "room_key_infos": room_key_infos.len(),
        "encrypted_rooms": encrypted_rooms,
        "member_changed_rooms": member_rooms,
    }))
}

// ---------------------------------------------------------------- avant de chiffrer

pub fn update_tracked_users(req: &str) -> Result<Value, OpErr> {
    #[derive(Deserialize)]
    struct R {
        users: Vec<String>,
    }
    let r: R = parse(req)?;
    let ids = users(&r.users);
    with_machine(|m| block_on(m.update_tracked_users(ids.iter().map(Deref::deref))).map_err(err))?;
    Ok(json!({ "tracked": ids.len() }))
}

/// Requête de réclamation de clés à usage unique pour les utilisateurs dont il manque des sessions Olm (ou `null`).
pub fn get_missing_sessions(req: &str) -> Result<Value, OpErr> {
    #[derive(Deserialize)]
    struct R {
        users: Vec<String>,
    }
    let r: R = parse(req)?;
    let ids = users(&r.users);
    let missing = with_machine(|m| block_on(m.get_missing_sessions(ids.iter().map(Deref::deref))).map_err(err))?;
    Ok(json!({ "request": missing.map(|(id, c)| keys_claim_json(id.as_str(), &c)) }))
}

/// Requêtes to-device qui partagent la clé de salon avec les appareils des membres.
pub fn share_room_key(req: &str) -> Result<Value, OpErr> {
    #[derive(Deserialize)]
    struct R {
        room_id: String,
        users: Vec<String>,
        #[serde(default)]
        only_allow_trusted_devices: bool,
        rotation_period_secs: Option<u64>,
        rotation_period_msgs: Option<u64>,
    }
    let r: R = parse(req)?;
    let room = room_id(&r.room_id)?;
    let mut settings = EncryptionSettings::default();
    if r.only_allow_trusted_devices {
        settings.sharing_strategy = CollectStrategy::OnlyTrustedDevices;
    }
    if let Some(s) = r.rotation_period_secs {
        settings.rotation_period = Duration::from_secs(s);
    }
    if let Some(n) = r.rotation_period_msgs {
        settings.rotation_period_msgs = n;
    }
    let ids = users(&r.users);
    let requests = with_machine(|m| {
        block_on(m.share_room_key(&room, ids.iter().map(Deref::deref), settings))
            .map_err(|e| OpErr::new("share_failed", e.to_string()))
    })?;
    Ok(json!({ "requests": requests.iter().map(|t| to_device_json(t)).collect::<Vec<_>>() }))
}

/// Oublie la session de groupe sortante d'un salon : la prochaine clé sera nouvelle et ne sera partagée qu'avec les membres actuels.
/// À appeler quand un membre a quitté le salon (sinon il pourrait lire les messages suivants).
pub fn discard_room_key(req: &str) -> Result<Value, OpErr> {
    #[derive(Deserialize)]
    struct R {
        room_id: String,
    }
    let r: R = parse(req)?;
    let room = room_id(&r.room_id)?;
    let discarded = with_machine(|m| block_on(m.discard_room_key(&room)).map_err(err))?;
    Ok(json!({ "discarded": discarded }))
}

// ---------------------------------------------------------------- chiffrer / déchiffrer

/// Chiffre un contenu d'événement pour un salon. ATTENTION : la clé du salon doit avoir été partagée avant
/// (`update_tracked_users`, `get_missing_sessions`, `share_room_key`, puis envoi et `mark_request_as_sent` de leurs requêtes),
/// sinon `matrix-sdk-crypto` panique, ce qui est ici une trappe Wasm : l'hôte ne doit jamais appeler `encrypt` à vide.
pub fn encrypt(req: &str) -> Result<Value, OpErr> {
    #[derive(Deserialize)]
    struct R {
        room_id: String,
        event_type: String,
        content: Value,
    }
    let r: R = parse(req)?;
    let room = room_id(&r.room_id)?;
    let content: Raw<AnyMessageLikeEventContent> = serde_json::from_str(&r.content.to_string())
        .map_err(|e| OpErr::new("invalid_request", format!("contenu invalide: {e}")))?;
    let result = with_machine(|m| {
        block_on(m.encrypt_room_event_raw(&room, &r.event_type, &content))
            .map_err(|e| OpErr::new("encrypt_failed", e.to_string()))
    })?;
    Ok(json!({ "content": serde_json::to_value(&result.content).map_err(err)? }))
}

fn map_megolm(e: MegolmError) -> OpErr {
    let msg = e.to_string();
    match e {
        MegolmError::MissingRoomKey(_) => OpErr::new("missing_room_key", msg),
        _ => OpErr::new("decryption_failed", msg),
    }
}

/// Déchiffre un événement `m.room.encrypted` (JSON complet : `event_id`, `sender`, `origin_server_ts`, `type`, `content`).
pub fn decrypt(req: &str) -> Result<Value, OpErr> {
    #[derive(Deserialize)]
    struct R {
        room_id: String,
        event: Value,
    }
    let r: R = parse(req)?;
    let room = room_id(&r.room_id)?;
    let event: Raw<_> = serde_json::from_str(&r.event.to_string())
        .map_err(|e| OpErr::new("invalid_request", format!("événement invalide: {e}")))?;
    let settings = DecryptionSettings { sender_device_trust_requirement: TrustRequirement::Untrusted };
    let decrypted = with_machine(|m| block_on(m.decrypt_room_event(&event, &room, &settings)).map_err(map_megolm))?;

    let mut out = json!({ "event": serde_json::from_str::<Value>(decrypted.event.json().get()).map_err(err)? });
    if let AlgorithmInfo::MegolmV1AesSha2 { curve25519_key, sender_claimed_keys, .. } =
        &decrypted.encryption_info.algorithm_info
    {
        out["sender_curve25519_key"] = json!(curve25519_key);
        out["claimed_ed25519_key"] = json!(sender_claimed_keys.get(&DeviceKeyAlgorithm::Ed25519));
    }
    Ok(out)
}
