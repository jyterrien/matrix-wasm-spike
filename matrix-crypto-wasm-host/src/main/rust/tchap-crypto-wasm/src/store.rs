//! Store persistant du `OlmMachine`.
//!
//! Un `MemoryStore` dont les changements durables sont aussi CONSIGNÉS dans un journal que l'hôte vide après chaque
//! opération (`store_ops` dans l'enveloppe de réponse, voir `lib.rs`) et applique à son propre stockage. Le module ne
//! touche donc jamais un disque : aucune fonction importée, l'ABI reste celle de JSON en entrée et en sortie.
//!
//! Ce qui est conservé : le compte Olm (identité et clés à usage unique), les sessions Olm et les sessions Megolm
//! entrantes. Le reste se reconstruit : sessions Megolm sortantes (une nouvelle est créée et repartagée), appareils et
//! identités des autres (requête `/keys/query`).
//!
//! Chaque valeur est chiffrée par un `StoreCipher` ; le chiffre lui-même est conservé sous la clé `cipher`, chiffré
//! par la clé de 32 octets de l'application. Sans clé, rien n'est consigné (mode mémoire).
//!
//! Copie adaptée du wrapper `EraseCryptoStoreError` de `matrix-sdk-crypto` (tag 0.19.0) : toutes les méthodes du trait
//! `CryptoStore` délèguent à `inner`, sauf les trois qui consignent. À régénérer à chaque changement de version.

use std::{cell::RefCell, collections::HashMap, fmt, sync::Arc};

use async_trait::async_trait;
use base64::{Engine as _, engine::general_purpose::STANDARD};
use matrix_sdk_common::cross_process_lock::CrossProcessLockGeneration;
use matrix_sdk_crypto::{
    Account, DeviceData, GossipRequest, SecretInfo, UserIdentityData,
    olm::{
        InboundGroupSession, OlmMessageHash, OutboundGroupSession, PrivateCrossSigningIdentity, SenderDataType, Session,
    },
    store::{
        CryptoStore, CryptoStoreError, MemoryStore, Result,
        types::{
            BackupKeys, Changes, DehydratedDeviceKey, PendingChanges, RoomKeyCounts, RoomKeyWithheldEntry,
            RoomPendingKeyBundleDetails, RoomSettings, StoredRoomKeyBundleData, TrackedUser,
        },
    },
    vodozemac::Curve25519PublicKey,
};
use matrix_sdk_store_encryption::StoreCipher;
use ruma::{DeviceId, OwnedDeviceId, RoomId, TransactionId, UserId, events::secret::request::SecretName};
use serde::{Serialize, de::DeserializeOwned};
use serde_json::{Value, json};
use zeroize::Zeroizing;

/// Clés du magasin de l'hôte.
pub const CIPHER_KEY: &str = "cipher";
pub const ACCOUNT_KEY: &str = "account";
pub const SESSION_PREFIX: &str = "session:";
pub const GROUP_SESSION_PREFIX: &str = "igs:";

/// Une écriture à appliquer au magasin de l'hôte.
pub enum StoreOp {
    Put { key: String, value: Vec<u8> },
    #[allow(dead_code)]
    Delete { key: String },
}

thread_local! {
    static JOURNAL: RefCell<Vec<StoreOp>> = const { RefCell::new(Vec::new()) };
}

pub fn push_op(op: StoreOp) {
    JOURNAL.with(|j| j.borrow_mut().push(op));
}

/// Vide le journal ; appelé par `dispatch` après chaque opération, succès ou échec.
pub fn drain_journal() -> Vec<StoreOp> {
    JOURNAL.with(|j| std::mem::take(&mut *j.borrow_mut()))
}

/// Forme JSON d'une écriture : `{"op":"put","key":...,"value":<base64>}` ou `{"op":"delete","key":...}`.
pub fn op_json(op: StoreOp) -> Value {
    match op {
        StoreOp::Put { key, value } => json!({ "op": "put", "key": key, "value": STANDARD.encode(value) }),
        StoreOp::Delete { key } => json!({ "op": "delete", "key": key }),
    }
}

/// `MemoryStore` + journal des changements durables.
pub struct PersistentStore {
    inner: MemoryStore,
    cipher: Option<Arc<StoreCipher>>,
}

impl fmt::Debug for PersistentStore {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("PersistentStore").field("persistent", &self.cipher.is_some()).finish_non_exhaustive()
    }
}

impl PersistentStore {
    /// Sans `cipher`, rien n'est consigné (état en mémoire seulement).
    pub fn new(cipher: Option<StoreCipher>) -> Self {
        Self { inner: MemoryStore::new(), cipher: cipher.map(Arc::new) }
    }

    /// Déchiffre une valeur lue du magasin de l'hôte.
    pub fn open<T: DeserializeOwned>(&self, bytes: &[u8]) -> std::result::Result<T, String> {
        let cipher = self.cipher.as_ref().ok_or("store sans clé")?;
        cipher.decrypt_value(bytes).map_err(|e| e.to_string())
    }

    /// Charge l'état relu du magasin de l'hôte DANS le `MemoryStore`, sans rien consigner (c'est déjà persistant).
    pub async fn restore(
        &self,
        account: Account,
        sessions: Vec<Session>,
        inbound_group_sessions: Vec<InboundGroupSession>,
    ) -> Result<()> {
        self.inner.save_pending_changes(PendingChanges { account: Some(account) }).await?;
        self.inner.save_changes(Changes { sessions, inbound_group_sessions, ..Default::default() }).await?;
        Ok(())
    }

    fn record<T: Serialize>(&self, key: String, value: &T) -> Result<()> {
        let Some(cipher) = &self.cipher else {
            return Ok(());
        };
        let bytes = cipher.encrypt_value(value).map_err(CryptoStoreError::backend)?;
        push_op(StoreOp::Put { key, value: bytes });
        Ok(())
    }

    async fn record_session(&self, session: &Session) -> Result<()> {
        if self.cipher.is_none() {
            return Ok(());
        }
        let key = format!("{SESSION_PREFIX}{}:{}", session.sender_key().to_base64(), session.session_id());
        self.record(key, &session.pickle().await)
    }

    async fn record_group_session(&self, session: &InboundGroupSession) -> Result<()> {
        if self.cipher.is_none() {
            return Ok(());
        }
        let key = format!("{GROUP_SESSION_PREFIX}{}:{}", session.room_id(), session.session_id());
        self.record(key, &session.pickle().await)
    }
}

#[cfg_attr(target_family = "wasm", async_trait(?Send))]
#[cfg_attr(not(target_family = "wasm"), async_trait)]
impl CryptoStore for PersistentStore {
    type Error = CryptoStoreError;

    async fn load_account(&self) -> Result<Option<Account>> {
        self.inner.load_account().await.map_err(Into::into)
    }

    async fn load_identity(&self) -> Result<Option<PrivateCrossSigningIdentity>> {
        self.inner.load_identity().await.map_err(Into::into)
    }

    async fn save_changes(&self, changes: Changes) -> Result<()> {
        for session in &changes.sessions {
            self.record_session(session).await?;
        }
        for group in &changes.inbound_group_sessions {
            self.record_group_session(group).await?;
        }
        self.inner.save_changes(changes).await.map_err(Into::into)
    }

    async fn save_pending_changes(&self, changes: PendingChanges) -> Result<()> {
        if let Some(account) = &changes.account {
            self.record(ACCOUNT_KEY.to_owned(), &account.pickle())?;
        }
        self.inner.save_pending_changes(changes).await.map_err(Into::into)
    }

    async fn save_inbound_group_sessions(
        &self,
        sessions: Vec<InboundGroupSession>,
        backed_up_to_version: Option<&str>,
    ) -> Result<()> {
        for group in &sessions {
            self.record_group_session(group).await?;
        }
        self.inner.save_inbound_group_sessions(sessions, backed_up_to_version).await.map_err(Into::into)
    }

    async fn get_sessions(&self, sender_key: &str) -> Result<Option<Vec<Session>>> {
        self.inner.get_sessions(sender_key).await.map_err(Into::into)
    }

    async fn get_inbound_group_session(
        &self,
        room_id: &RoomId,
        session_id: &str,
    ) -> Result<Option<InboundGroupSession>> {
        self.inner.get_inbound_group_session(room_id, session_id).await.map_err(Into::into)
    }

    async fn get_inbound_group_sessions(&self) -> Result<Vec<InboundGroupSession>> {
        self.inner.get_inbound_group_sessions().await.map_err(Into::into)
    }

    async fn get_inbound_group_sessions_by_room_id(
        &self,
        room_id: &RoomId,
    ) -> Result<Vec<InboundGroupSession>> {
        self.inner.get_inbound_group_sessions_by_room_id(room_id).await.map_err(Into::into)
    }

    async fn get_inbound_group_sessions_for_device_batch(
        &self,
        curve_key: Curve25519PublicKey,
        sender_data_type: SenderDataType,
        after_session_id: Option<String>,
        limit: usize,
    ) -> Result<Vec<InboundGroupSession>> {
        self.inner
            .get_inbound_group_sessions_for_device_batch(
                curve_key,
                sender_data_type,
                after_session_id,
                limit,
            )
            .await
            .map_err(Into::into)
    }

    async fn inbound_group_session_counts(
        &self,
        backup_version: Option<&str>,
    ) -> Result<RoomKeyCounts> {
        self.inner.inbound_group_session_counts(backup_version).await.map_err(Into::into)
    }
    async fn inbound_group_sessions_for_backup(
        &self,
        backup_version: &str,
        limit: usize,
    ) -> Result<Vec<InboundGroupSession>> {
        self.inner.inbound_group_sessions_for_backup(backup_version, limit).await.map_err(Into::into)
    }

    async fn mark_inbound_group_sessions_as_backed_up(
        &self,
        backup_version: &str,
        room_and_session_ids: &[(&RoomId, &str)],
    ) -> Result<()> {
        self.inner
            .mark_inbound_group_sessions_as_backed_up(backup_version, room_and_session_ids)
            .await
            .map_err(Into::into)
    }

    async fn reset_backup_state(&self) -> Result<()> {
        self.inner.reset_backup_state().await.map_err(Into::into)
    }

    async fn load_backup_keys(&self) -> Result<BackupKeys> {
        self.inner.load_backup_keys().await.map_err(Into::into)
    }

    async fn load_dehydrated_device_pickle_key(&self) -> Result<Option<DehydratedDeviceKey>> {
        self.inner.load_dehydrated_device_pickle_key().await.map_err(Into::into)
    }

    async fn delete_dehydrated_device_pickle_key(&self) -> Result<(), Self::Error> {
        self.inner.delete_dehydrated_device_pickle_key().await.map_err(Into::into)
    }

    async fn get_outbound_group_session(
        &self,
        room_id: &RoomId,
    ) -> Result<Option<OutboundGroupSession>> {
        self.inner.get_outbound_group_session(room_id).await.map_err(Into::into)
    }

    async fn load_tracked_users(&self) -> Result<Vec<TrackedUser>> {
        self.inner.load_tracked_users().await.map_err(Into::into)
    }

    async fn save_tracked_users(&self, users: &[(&UserId, bool)]) -> Result<()> {
        self.inner.save_tracked_users(users).await.map_err(Into::into)
    }

    async fn get_device(
        &self,
        user_id: &UserId,
        device_id: &DeviceId,
    ) -> Result<Option<DeviceData>> {
        self.inner.get_device(user_id, device_id).await.map_err(Into::into)
    }

    async fn get_user_devices(
        &self,
        user_id: &UserId,
    ) -> Result<HashMap<OwnedDeviceId, DeviceData>> {
        self.inner.get_user_devices(user_id).await.map_err(Into::into)
    }

    async fn get_own_device(&self) -> Result<DeviceData> {
        self.inner.get_own_device().await.map_err(Into::into)
    }

    async fn get_user_identity(&self, user_id: &UserId) -> Result<Option<UserIdentityData>> {
        self.inner.get_user_identity(user_id).await.map_err(Into::into)
    }

    async fn is_message_known(&self, message_hash: &OlmMessageHash) -> Result<bool> {
        self.inner.is_message_known(message_hash).await.map_err(Into::into)
    }

    async fn get_outgoing_secret_requests(
        &self,
        request_id: &TransactionId,
    ) -> Result<Option<GossipRequest>> {
        self.inner.get_outgoing_secret_requests(request_id).await.map_err(Into::into)
    }

    async fn get_secret_request_by_info(
        &self,
        secret_info: &SecretInfo,
    ) -> Result<Option<GossipRequest>> {
        self.inner.get_secret_request_by_info(secret_info).await.map_err(Into::into)
    }

    async fn get_unsent_secret_requests(&self) -> Result<Vec<GossipRequest>> {
        self.inner.get_unsent_secret_requests().await.map_err(Into::into)
    }

    async fn delete_outgoing_secret_requests(&self, request_id: &TransactionId) -> Result<()> {
        self.inner.delete_outgoing_secret_requests(request_id).await.map_err(Into::into)
    }

    async fn get_secrets_from_inbox(
        &self,
        secret_name: &SecretName,
    ) -> Result<Vec<Zeroizing<String>>> {
        self.inner.get_secrets_from_inbox(secret_name).await.map_err(Into::into)
    }

    async fn delete_secrets_from_inbox(&self, secret_name: &SecretName) -> Result<()> {
        self.inner.delete_secrets_from_inbox(secret_name).await.map_err(Into::into)
    }

    async fn get_withheld_info(
        &self,
        room_id: &RoomId,
        session_id: &str,
    ) -> Result<Option<RoomKeyWithheldEntry>, Self::Error> {
        self.inner.get_withheld_info(room_id, session_id).await.map_err(Into::into)
    }

    async fn get_withheld_sessions_by_room_id(
        &self,
        room_id: &RoomId,
    ) -> Result<Vec<RoomKeyWithheldEntry>, Self::Error> {
        self.inner.get_withheld_sessions_by_room_id(room_id).await.map_err(Into::into)
    }

    async fn get_room_settings(&self, room_id: &RoomId) -> Result<Option<RoomSettings>> {
        self.inner.get_room_settings(room_id).await.map_err(Into::into)
    }

    async fn get_received_room_key_bundle_data(
        &self,
        room_id: &RoomId,
        user_id: &UserId,
    ) -> Result<Option<StoredRoomKeyBundleData>> {
        self.inner.get_received_room_key_bundle_data(room_id, user_id).await.map_err(Into::into)
    }

    async fn has_downloaded_all_room_keys(&self, room_id: &RoomId) -> Result<bool, Self::Error> {
        self.inner.has_downloaded_all_room_keys(room_id).await.map_err(Into::into)
    }

    async fn get_pending_key_bundle_details_for_room(
        &self,
        room_id: &RoomId,
    ) -> Result<Option<RoomPendingKeyBundleDetails>, Self::Error> {
        self.inner.get_pending_key_bundle_details_for_room(room_id).await.map_err(Into::into)
    }

    async fn get_all_rooms_pending_key_bundles(
        &self,
    ) -> Result<Vec<RoomPendingKeyBundleDetails>, Self::Error> {
        self.inner.get_all_rooms_pending_key_bundles().await.map_err(Into::into)
    }

    async fn get_custom_value(&self, key: &str) -> Result<Option<Vec<u8>>, Self::Error> {
        self.inner.get_custom_value(key).await.map_err(Into::into)
    }

    async fn set_custom_value(&self, key: &str, value: Vec<u8>) -> Result<(), Self::Error> {
        self.inner.set_custom_value(key, value).await.map_err(Into::into)
    }

    async fn remove_custom_value(&self, key: &str) -> Result<(), Self::Error> {
        self.inner.remove_custom_value(key).await.map_err(Into::into)
    }

    async fn try_take_leased_lock(
        &self,
        lease_duration_ms: u32,
        key: &str,
        holder: &str,
    ) -> Result<Option<CrossProcessLockGeneration>, Self::Error> {
        self.inner.try_take_leased_lock(lease_duration_ms, key, holder).await.map_err(Into::into)
    }

    async fn next_batch_token(&self) -> Result<Option<String>, Self::Error> {
        self.inner.next_batch_token().await.map_err(Into::into)
    }

    async fn close(&self) -> Result<(), Self::Error> {
        self.inner.close().await.map_err(Into::into)
    }

    async fn reopen(&self) -> Result<(), Self::Error> {
        self.inner.reopen().await.map_err(Into::into)
    }

    async fn get_size(&self) -> Result<Option<usize>, Self::Error> {
        self.inner.get_size().await.map_err(Into::into)
    }
}
