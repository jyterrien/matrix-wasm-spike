//! Spike paliers 0 et 1 : vodozemac (Megolm) exposé en ABI C pour un hôte JVM.
//!
//! ABI (cible `wasm32-wasip1`, pas de wasm-bindgen, pas de component model) :
//!
//! * `add(a, b) -> i32`                      palier 0 : appel pur, sans mémoire
//! * `alloc(len) -> ptr` / `dealloc(ptr,len)` mémoire de l'invité, utilisée par l'hôte
//! * `invoke(op_ptr, op_len, req_ptr, req_len) -> u64`
//!       dispatch JSON : `op` = nom de l'opération (UTF-8), `req` = JSON.
//!       Retour : `(ptr << 32) | len` d'un buffer JSON que l'HÔTE doit libérer
//!       avec `dealloc(ptr, len)`.
//!
//! Enveloppe de réponse : `{"ok":true,"data":{...}}` ou `{"ok":false,"error":"..."}`.

use std::cell::RefCell;
use std::collections::HashMap;

use serde::Deserialize;
use serde_json::{json, Value};
use vodozemac::megolm::{
    GroupSession, InboundGroupSession, MegolmMessage, SessionConfig, SessionKey,
};
use vodozemac::{Curve25519PublicKey, Curve25519SecretKey};

// ---------------------------------------------------------------- état (mono-thread)

#[derive(Default)]
struct State {
    next_handle: u32,
    outbound: HashMap<u32, GroupSession>,
    inbound: HashMap<u32, InboundGroupSession>,
}

impl State {
    fn new_handle(&mut self) -> u32 {
        self.next_handle += 1;
        self.next_handle
    }
}

thread_local! {
    static STATE: RefCell<State> = RefCell::new(State::default());
}

// ---------------------------------------------------------------- dispatch (testable en natif)

/// Point d'entrée logique : opération + requête JSON -> réponse JSON (enveloppe).
pub fn dispatch(op: &str, req: &str) -> String {
    let result = match op {
        // palier 0
        "ping" => Ok(json!({ "pong": true })),
        "version" => Ok(json!({ "spike": env!("CARGO_PKG_VERSION") })),
        "random_key" => op_random_key(),
        // palier 1
        "megolm_outbound_new" => op_megolm_outbound_new(),
        "megolm_outbound_encrypt" => parse(req).and_then(op_megolm_outbound_encrypt),
        "megolm_inbound_new" => parse(req).and_then(op_megolm_inbound_new),
        "megolm_inbound_decrypt" => parse(req).and_then(op_megolm_inbound_decrypt),
        "release" => parse(req).and_then(op_release),
        other => Err(format!("opération inconnue: {other}")),
    };
    match result {
        Ok(data) => json!({ "ok": true, "data": data }).to_string(),
        Err(e) => json!({ "ok": false, "error": e }).to_string(),
    }
}

fn parse<T: for<'de> Deserialize<'de>>(req: &str) -> Result<T, String> {
    serde_json::from_str(req).map_err(|e| format!("requête JSON invalide: {e}"))
}

// ---------------------------------------------------------------- palier 0

/// Exerce le générateur aléatoire (WASI `random_get` sous Wasm).
fn op_random_key() -> Result<Value, String> {
    let secret = Curve25519SecretKey::new();
    let public = Curve25519PublicKey::from(&secret);
    Ok(json!({ "curve25519_public": public.to_base64() }))
}

// ---------------------------------------------------------------- palier 1 (Megolm)

fn op_megolm_outbound_new() -> Result<Value, String> {
    let session = GroupSession::new(SessionConfig::version_1());
    let session_id = session.session_id();
    let session_key = session.session_key().to_base64();
    let handle = STATE.with(|s| {
        let mut s = s.borrow_mut();
        let h = s.new_handle();
        s.outbound.insert(h, session);
        h
    });
    Ok(json!({ "handle": handle, "session_id": session_id, "session_key": session_key }))
}

#[derive(Deserialize)]
struct EncryptReq {
    handle: u32,
    plaintext: String,
}

fn op_megolm_outbound_encrypt(req: EncryptReq) -> Result<Value, String> {
    STATE.with(|s| {
        let mut s = s.borrow_mut();
        let session = s
            .outbound
            .get_mut(&req.handle)
            .ok_or_else(|| format!("handle outbound inconnu: {}", req.handle))?;
        let msg = session.encrypt(req.plaintext.as_bytes());
        Ok(json!({ "message": msg.to_base64(), "message_index": msg.message_index() }))
    })
}

#[derive(Deserialize)]
struct InboundNewReq {
    session_key: String,
}

fn op_megolm_inbound_new(req: InboundNewReq) -> Result<Value, String> {
    let key = SessionKey::from_base64(&req.session_key).map_err(|e| format!("clé invalide: {e}"))?;
    let session = InboundGroupSession::new(&key, SessionConfig::version_1());
    let session_id = session.session_id();
    let first = session.first_known_index();
    let handle = STATE.with(|s| {
        let mut s = s.borrow_mut();
        let h = s.new_handle();
        s.inbound.insert(h, session);
        h
    });
    Ok(json!({ "handle": handle, "session_id": session_id, "first_known_index": first }))
}

#[derive(Deserialize)]
struct DecryptReq {
    handle: u32,
    message: String,
}

fn op_megolm_inbound_decrypt(req: DecryptReq) -> Result<Value, String> {
    let msg = MegolmMessage::from_base64(&req.message).map_err(|e| format!("message invalide: {e}"))?;
    STATE.with(|s| {
        let mut s = s.borrow_mut();
        let session = s
            .inbound
            .get_mut(&req.handle)
            .ok_or_else(|| format!("handle inbound inconnu: {}", req.handle))?;
        let dec = session.decrypt(&msg).map_err(|e| format!("déchiffrement impossible: {e}"))?;
        let plaintext = String::from_utf8(dec.plaintext).map_err(|e| format!("UTF-8 invalide: {e}"))?;
        Ok(json!({ "plaintext": plaintext, "message_index": dec.message_index }))
    })
}

#[derive(Deserialize)]
struct ReleaseReq {
    handle: u32,
}

fn op_release(req: ReleaseReq) -> Result<Value, String> {
    STATE.with(|s| {
        let mut s = s.borrow_mut();
        let removed = s.outbound.remove(&req.handle).is_some() | s.inbound.remove(&req.handle).is_some();
        Ok(json!({ "released": removed }))
    })
}

// ---------------------------------------------------------------- ABI C

/// Palier 0 : appel pur, aucune mémoire échangée.
#[no_mangle]
pub extern "C" fn add(a: i32, b: i32) -> i32 {
    a.wrapping_add(b)
}

/// Alloue `len` octets dans la mémoire de l'invité (pour que l'hôte y écrive).
#[no_mangle]
pub extern "C" fn alloc(len: usize) -> *mut u8 {
    Box::into_raw(vec![0u8; len].into_boxed_slice()) as *mut u8
}

/// Libère un buffer rendu par `alloc` ou par `invoke`.
///
/// # Safety
/// `ptr`/`len` doivent provenir d'un `alloc` ou d'un retour d'`invoke`, une seule fois.
#[no_mangle]
pub unsafe extern "C" fn dealloc(ptr: *mut u8, len: usize) {
    if !ptr.is_null() {
        drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(ptr, len)));
    }
}

/// Dispatch JSON. Retourne `(ptr << 32) | len`; l'hôte libère avec `dealloc`.
///
/// # Safety
/// Les pointeurs doivent désigner `*_len` octets valides de la mémoire de l'invité.
#[no_mangle]
pub unsafe extern "C" fn invoke(
    op_ptr: *const u8,
    op_len: usize,
    req_ptr: *const u8,
    req_len: usize,
) -> u64 {
    let op = std::str::from_utf8(std::slice::from_raw_parts(op_ptr, op_len)).unwrap_or("");
    let req = std::str::from_utf8(std::slice::from_raw_parts(req_ptr, req_len)).unwrap_or("");
    let out = dispatch(op, req).into_bytes().into_boxed_slice();
    let len = out.len();
    let ptr = Box::into_raw(out) as *mut u8;
    ((ptr as usize as u64) << 32) | (len as u64)
}

// ---------------------------------------------------------------- tests natifs

#[cfg(test)]
mod tests {
    use super::*;

    fn data(resp: &str) -> Value {
        let v: Value = serde_json::from_str(resp).unwrap();
        assert_eq!(v["ok"], true, "réponse en erreur: {resp}");
        v["data"].clone()
    }

    #[test]
    fn palier0_ping_version_random() {
        assert_eq!(data(&dispatch("ping", ""))["pong"], true);
        assert_eq!(data(&dispatch("version", ""))["spike"], "0.1.0");
        let a = data(&dispatch("random_key", ""))["curve25519_public"].as_str().unwrap().to_owned();
        let b = data(&dispatch("random_key", ""))["curve25519_public"].as_str().unwrap().to_owned();
        assert_ne!(a, b, "deux clés aléatoires ne doivent pas être égales");
    }

    #[test]
    fn palier1_megolm_roundtrip() {
        let out = data(&dispatch("megolm_outbound_new", ""));
        let (oh, key) = (out["handle"].as_u64().unwrap(), out["session_key"].as_str().unwrap().to_owned());

        let inb = data(&dispatch("megolm_inbound_new", &json!({ "session_key": key }).to_string()));
        let ih = inb["handle"].as_u64().unwrap();
        assert_eq!(inb["session_id"], out["session_id"]);

        for (i, text) in ["Bonjour Tchap", "deuxième message – é à ü 🔐"].iter().enumerate() {
            let enc = data(&dispatch(
                "megolm_outbound_encrypt",
                &json!({ "handle": oh, "plaintext": text }).to_string(),
            ));
            assert_eq!(enc["message_index"], i as u64);
            let dec = data(&dispatch(
                "megolm_inbound_decrypt",
                &json!({ "handle": ih, "message": enc["message"] }).to_string(),
            ));
            assert_eq!(dec["plaintext"], *text);
            assert_eq!(dec["message_index"], i as u64);
        }
        assert_eq!(data(&dispatch("release", &json!({ "handle": oh }).to_string()))["released"], true);
    }

    #[test]
    fn erreurs_propres() {
        let v: Value = serde_json::from_str(&dispatch("nope", "")).unwrap();
        assert_eq!(v["ok"], false);
        let v: Value = serde_json::from_str(&dispatch("megolm_inbound_decrypt", "{\"handle\":99,\"message\":\"AAAA\"}")).unwrap();
        assert_eq!(v["ok"], false);
    }
}
