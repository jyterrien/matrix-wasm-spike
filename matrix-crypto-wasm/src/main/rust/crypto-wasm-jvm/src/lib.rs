//! Palier 2 (amorce) : OlmMachine de matrix-sdk-crypto en wasm32-wasip1.
use std::cell::RefCell;

use matrix_sdk_crypto::OlmMachine;
use ruma::{OwnedDeviceId, UserId};
use serde::Deserialize;
use serde_json::{json, Value};
use vodozemac::olm::{Account, OlmMessage, SessionConfig};
use vodozemac::Curve25519PublicKey;

/// Expéditeur + destinataires (clé d'identité, clé à usage unique) préparés pour le bench de partage de clé.
struct Fanout {
    sender: Account,
    recipients: Vec<(Curve25519PublicKey, Curve25519PublicKey)>,
}

thread_local! {
    static MACHINE: RefCell<Option<OlmMachine>> = const { RefCell::new(None) };
    static FANOUT: RefCell<Option<Fanout>> = const { RefCell::new(None) };
}

#[derive(serde::Deserialize)]
struct NewReq {
    user_id: String,
    device_id: String,
}

pub fn dispatch(op: &str, req: &str) -> String {
    let r: Result<Value, String> = match op {
        "ping" => Ok(json!({ "pong": true })),
        "machine_new" => serde_json::from_str::<NewReq>(req)
            .map_err(|e| e.to_string())
            .and_then(machine_new),
        "identity_keys" => identity_keys(),
        "outgoing_requests" => outgoing_requests(),
        // palier 2 : coût des opérations Olm répétées (niveau vodozemac, hors OlmMachine)
        "olm_session_bench" => serde_json::from_str::<SessionBenchReq>(req)
            .map_err(|e| e.to_string())
            .and_then(olm_session_bench),
        "olm_fanout_prepare" => serde_json::from_str::<FanoutReq>(req)
            .map_err(|e| e.to_string())
            .and_then(olm_fanout_prepare),
        "olm_fanout_run" => olm_fanout_run(),
        other => Err(format!("opération inconnue: {other}")),
    };
    match r {
        Ok(d) => json!({ "ok": true, "data": d }).to_string(),
        Err(e) => json!({ "ok": false, "error": e }).to_string(),
    }
}

fn machine_new(req: NewReq) -> Result<Value, String> {
    let user_id = UserId::parse(&req.user_id).map_err(|e| e.to_string())?;
    let device_id = OwnedDeviceId::from(req.device_id);
    // Store en mémoire par défaut (OlmMachine::new). Le store persistant viendra ensuite.
    let machine = futures_executor::block_on(OlmMachine::new(&user_id, &device_id));
    MACHINE.with(|m| *m.borrow_mut() = Some(machine));
    Ok(json!({ "created": true }))
}

fn identity_keys() -> Result<Value, String> {
    MACHINE.with(|m| {
        let m = m.borrow();
        let machine = m.as_ref().ok_or("machine non initialisée")?;
        let keys = machine.identity_keys();
        Ok(json!({
            "ed25519": keys.ed25519.to_base64(),
            "curve25519": keys.curve25519.to_base64(),
        }))
    })
}

fn outgoing_requests() -> Result<Value, String> {
    MACHINE.with(|m| {
        let m = m.borrow();
        let machine = m.as_ref().ok_or("machine non initialisée")?;
        let reqs = futures_executor::block_on(machine.outgoing_requests()).map_err(|e| e.to_string())?;
        let kinds: Vec<Value> = reqs
            .iter()
            .map(|r| json!({ "request_id": r.request_id().to_string() }))
            .collect();
        Ok(json!({ "count": kinds.len(), "requests": kinds }))
    })
}

fn default_rounds() -> u32 { 1 }
fn default_messages() -> u32 { 10 }
fn default_devices() -> u32 { 10 }

#[derive(Deserialize)]
struct SessionBenchReq {
    #[serde(default = "default_rounds")]
    rounds: u32,
    #[serde(default = "default_messages")]
    messages: u32,
}

#[derive(Deserialize)]
struct FanoutReq {
    #[serde(default = "default_devices")]
    devices: u32,
}

/// `rounds` fois : deux comptes, session sortante, premier message (PreKey), session entrante,
/// puis `messages` messages en alternance (avancement du ratchet). Mesure le coût crypto d'une conversation Olm.
fn olm_session_bench(req: SessionBenchReq) -> Result<Value, String> {
    let payload = vec![b'x'; 200];
    for _ in 0..req.rounds {
        let alice = Account::new();
        let mut bob = Account::new();
        let otk = *bob.generate_one_time_keys(1).created.first().ok_or("aucune clé à usage unique")?;
        let a_id = alice.identity_keys().curve25519;
        let b_id = bob.identity_keys().curve25519;

        let mut a_sess = alice
            .create_outbound_session(SessionConfig::version_2(), b_id, otk)
            .map_err(|e| e.to_string())?;
        let first = a_sess.encrypt(&payload).map_err(|e| e.to_string())?;
        let OlmMessage::PreKey(pre_key) = first else {
            return Err("le premier message devrait être un PreKey".into());
        };
        let created = bob
            .create_inbound_session(SessionConfig::version_2(), a_id, &pre_key)
            .map_err(|e| e.to_string())?;
        if created.plaintext != payload {
            return Err("texte clair du premier message incorrect".into());
        }
        let mut b_sess = created.session;

        for i in 0..req.messages {
            let (from, to) = if i % 2 == 0 { (&mut b_sess, &mut a_sess) } else { (&mut a_sess, &mut b_sess) };
            let msg = from.encrypt(&payload).map_err(|e| e.to_string())?;
            let plain = to.decrypt(&msg).map_err(|e| e.to_string())?;
            if plain != payload {
                return Err("aller-retour Olm incorrect".into());
            }
        }
    }
    Ok(json!({ "rounds": req.rounds, "messages_per_round": req.messages }))
}

/// Prépare un expéditeur et `devices` destinataires (comptes + clé à usage unique), hors du chronométrage.
fn olm_fanout_prepare(req: FanoutReq) -> Result<Value, String> {
    let sender = Account::new();
    let mut recipients = Vec::with_capacity(req.devices as usize);
    for _ in 0..req.devices {
        let mut acc = Account::new();
        let otk = *acc.generate_one_time_keys(1).created.first().ok_or("aucune clé à usage unique")?;
        recipients.push((acc.identity_keys().curve25519, otk));
    }
    FANOUT.with(|f| *f.borrow_mut() = Some(Fanout { sender, recipients }));
    Ok(json!({ "devices": req.devices }))
}

/// Équivalent du partage d'une clé de salon : pour chaque destinataire, une session sortante et un message chiffré (~300 octets).
fn olm_fanout_run() -> Result<Value, String> {
    FANOUT.with(|f| {
        let f = f.borrow();
        let fan = f.as_ref().ok_or("olm_fanout_prepare non appelé")?;
        let room_key = vec![b'k'; 300];
        let mut sent = 0u32;
        for (identity, otk) in &fan.recipients {
            let mut s = fan
                .sender
                .create_outbound_session(SessionConfig::version_2(), *identity, *otk)
                .map_err(|e| e.to_string())?;
            s.encrypt(&room_key).map_err(|e| e.to_string())?;
            sent += 1;
        }
        Ok(json!({ "sessions": sent }))
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn alloc(len: usize) -> *mut u8 {
    Box::into_raw(vec![0u8; len].into_boxed_slice()) as *mut u8
}

/// # Safety
/// ptr/len doivent provenir de `alloc` ou d'un retour d'`invoke`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dealloc(ptr: *mut u8, len: usize) {
    if !ptr.is_null() {
        drop(unsafe { Box::from_raw(std::ptr::slice_from_raw_parts_mut(ptr, len)) });
    }
}

/// # Safety
/// Pointeurs valides sur `*_len` octets de la mémoire de l'invité.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn invoke(op_ptr: *const u8, op_len: usize, req_ptr: *const u8, req_len: usize) -> u64 {
    let op = std::str::from_utf8(unsafe { std::slice::from_raw_parts(op_ptr, op_len) }).unwrap_or("");
    let req = std::str::from_utf8(unsafe { std::slice::from_raw_parts(req_ptr, req_len) }).unwrap_or("");
    let out = dispatch(op, req).into_bytes().into_boxed_slice();
    let len = out.len();
    let ptr = Box::into_raw(out) as *mut u8;
    ((ptr as usize as u64) << 32) | (len as u64)
}
