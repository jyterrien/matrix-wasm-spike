//! Crypto Matrix (matrix-sdk-crypto, `OlmMachine`) compilée en Wasm pour un hôte JVM.
//!
//! ABI (cible `wasm32-wasip1`, pas de wasm-bindgen, pas de component model) :
//!
//! * `alloc(len) -> ptr` / `dealloc(ptr, len)` : mémoire de l'invité, utilisée par l'hôte
//! * `invoke(op_ptr, op_len, req_ptr, req_len) -> u64` : dispatch JSON ; retour `(ptr << 32) | len`
//!   d'un buffer JSON que l'HÔTE doit libérer avec `dealloc(ptr, len)`.
//!
//! Enveloppe de réponse : `{"ok":true,"data":{...}}` ou `{"ok":false,"error":"...","code":"..."}`, avec en plus
//! `"store_ops":[...]` quand l'état durable a changé (voir `store.rs`) : l'hôte les applique avant d'utiliser le résultat.
//! Tout est en JSON ; aucun état n'est partagé avec l'hôte en dehors des appels.

mod flow;
mod store;

use std::cell::RefCell;

use matrix_sdk_crypto::OlmMachine;
use serde_json::{Value, json};

/// Erreur d'une opération : un code stable (pour que l'hôte réagisse) et un message lisible.
pub struct OpErr {
    pub code: &'static str,
    pub message: String,
}

impl OpErr {
    pub fn new(code: &'static str, message: impl Into<String>) -> Self {
        OpErr { code, message: message.into() }
    }
}

impl From<String> for OpErr {
    fn from(message: String) -> Self {
        OpErr { code: "error", message }
    }
}

impl From<&str> for OpErr {
    fn from(message: &str) -> Self {
        OpErr { code: "error", message: message.to_owned() }
    }
}

thread_local! {
    static MACHINE: RefCell<Option<OlmMachine>> = const { RefCell::new(None) };
}

/// Accès à la machine, ou erreur `not_started` si `machine_new` n'a pas été appelé.
pub(crate) fn with_machine<T>(f: impl FnOnce(&OlmMachine) -> Result<T, OpErr>) -> Result<T, OpErr> {
    MACHINE.with(|m| {
        let m = m.borrow();
        let machine = m.as_ref().ok_or_else(|| OpErr::new("not_started", "machine non initialisée"))?;
        f(machine)
    })
}

pub(crate) fn set_machine(machine: OlmMachine) {
    MACHINE.with(|m| *m.borrow_mut() = Some(machine));
}

/// Point d'entrée logique : opération + requête JSON -> réponse JSON (enveloppe).
pub fn dispatch(op: &str, req: &str) -> String {
    let result: Result<Value, OpErr> = match op {
        "ping" => Ok(json!({ "pong": true })),
        "version" => Ok(json!({ "module": env!("CARGO_PKG_VERSION") })),
        "machine_new" => flow::machine_new(req),
        "identity_keys" => flow::identity_keys(),
        "receive_sync" => flow::receive_sync(req),
        "outgoing_requests" => flow::outgoing_requests(),
        "mark_request_as_sent" => flow::mark_request_as_sent(req),
        "update_tracked_users" => flow::update_tracked_users(req),
        "get_missing_sessions" => flow::get_missing_sessions(req),
        "share_room_key" => flow::share_room_key(req),
        "discard_room_key" => flow::discard_room_key(req),
        "encrypt" => flow::encrypt(req),
        "decrypt" => flow::decrypt(req),
        other => Err(OpErr::new("unknown_op", format!("opération inconnue: {other}"))),
    };
    let mut envelope = match result {
        Ok(data) => json!({ "ok": true, "data": data }),
        Err(e) => json!({ "ok": false, "error": e.message, "code": e.code }),
    };
    // Écritures durables à appliquer par l'hôte AVANT d'utiliser le résultat (succès ou échec : l'état a pu changer)
    let ops = store::drain_journal();
    if !ops.is_empty() {
        envelope["store_ops"] = Value::Array(ops.into_iter().map(store::op_json).collect());
    }
    envelope.to_string()
}

// ---------------------------------------------------------------- ABI C

/// Alloue `len` octets dans la mémoire de l'invité (pour que l'hôte y écrive).
#[unsafe(no_mangle)]
pub extern "C" fn alloc(len: usize) -> *mut u8 {
    Box::into_raw(vec![0u8; len].into_boxed_slice()) as *mut u8
}

/// Libère un buffer rendu par `alloc` ou par `invoke`.
///
/// # Safety
/// `ptr`/`len` doivent provenir d'un `alloc` ou d'un retour d'`invoke`, une seule fois.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dealloc(ptr: *mut u8, len: usize) {
    if !ptr.is_null() {
        drop(unsafe { Box::from_raw(std::ptr::slice_from_raw_parts_mut(ptr, len)) });
    }
}

/// Dispatch JSON. Retourne `(ptr << 32) | len` ; l'hôte libère avec `dealloc`.
///
/// # Safety
/// Les pointeurs doivent désigner `*_len` octets valides de la mémoire de l'invité.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn invoke(op_ptr: *const u8, op_len: usize, req_ptr: *const u8, req_len: usize) -> u64 {
    let op = std::str::from_utf8(unsafe { std::slice::from_raw_parts(op_ptr, op_len) }).unwrap_or("");
    let req = std::str::from_utf8(unsafe { std::slice::from_raw_parts(req_ptr, req_len) }).unwrap_or("");
    let out = dispatch(op, req).into_bytes().into_boxed_slice();
    let len = out.len();
    let ptr = Box::into_raw(out) as *mut u8;
    ((ptr as usize as u64) << 32) | (len as u64)
}
