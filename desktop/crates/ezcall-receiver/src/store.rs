//! SQLite-backed encrypted receiver vault.
//!
//! A 32-byte vault key is injected by the host application (derived from or
//! stored beside the OS keychain credential). Sensitive text fields (`body`,
//! `address`, contact `name`, `numbers` and `photo`) are sealed with
//! AES-256-GCM; the associated data binds the table, column and row id so a
//! ciphertext cannot be moved between rows or fields.
//!
//! Recordings downloaded over the LAN are stored separately as chunked
//! AES-256-GCM files in a sibling `*.recordings` directory using the same key.

use crate::model::{
    is_sha_or_uuid_recording_id, parse_call, parse_contact, parse_sms, Direction, ReceivedCall,
    ReceivedContact, ReceivedSms, ReceiverData, SmsCursor, SmsLocal,
};
use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use rand::RngCore;
use rusqlite::{params, Connection, OptionalExtension, Transaction};
use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::path::{Path, PathBuf};
use thiserror::Error;
use zeroize::{Zeroize, Zeroizing};

const RECORDING_MAGIC: &[u8; 4] = b"EZR1";
const RECORDING_CHUNK: usize = 64 * 1024;
/// Maximum plaintext size of a downloaded recording.
pub const MAX_RECORDING_BYTES: u64 = 500_000_000;

#[derive(Debug, Error)]
pub enum StoreError {
    #[error("database error: {0}")]
    Sql(#[from] rusqlite::Error),
    #[error("file error: {0}")]
    Io(#[from] io::Error),
    #[error("stored data failed authentication or is corrupt")]
    Decrypt,
    #[error("stored data is malformed: {0}")]
    Corrupt(String),
    #[error("encryption failed")]
    Crypto,
    #[error("invalid recording id")]
    InvalidRecordingId,
    #[error("recording store is unavailable")]
    NoRecordingStore,
}

#[derive(Clone)]
pub struct RecordingStore {
    dir: PathBuf,
    key: [u8; 32],
}

pub struct RecordingWriter {
    store: RecordingStore,
    id: String,
    path: PathBuf,
    file: Option<BufWriter<File>>,
    seq: u64,
    bytes_written: u64,
    finished: bool,
}

impl std::fmt::Debug for RecordingStore {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RecordingStore")
            .field("dir", &self.dir)
            .finish_non_exhaustive()
    }
}

impl Drop for RecordingStore {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

impl RecordingStore {
    pub fn new(dir: PathBuf, key: [u8; 32]) -> Self {
        Self { dir, key }
    }

    pub fn dir(&self) -> &Path {
        &self.dir
    }

    fn file_for(&self, id: &str) -> Result<PathBuf, StoreError> {
        if !is_sha_or_uuid_recording_id(id) {
            return Err(StoreError::InvalidRecordingId);
        }
        Ok(self.dir.join(format!("{id}.ezrec")))
    }

    pub fn contains(&self, id: &str) -> bool {
        self.file_for(id).is_ok_and(|path| path.is_file())
    }

    pub fn begin(&self, id: &str) -> Result<RecordingWriter, StoreError> {
        let _final_path = self.file_for(id)?;
        fs::create_dir_all(&self.dir)?;
        // A unique partial filename prevents a stale/aborted transfer from
        // colliding with a newer download of the same recording id.
        let temp = self
            .dir
            .join(format!("{id}.{}.part", uuid::Uuid::new_v4().simple()));
        let mut file = BufWriter::new(File::create(&temp)?);
        file.write_all(RECORDING_MAGIC)?;
        Ok(RecordingWriter {
            store: self.clone(),
            id: id.to_owned(),
            path: temp,
            file: Some(file),
            seq: 0,
            bytes_written: 0,
            finished: false,
        })
    }

    pub fn read(&self, id: &str) -> Result<Vec<u8>, StoreError> {
        let path = self.file_for(id)?;
        let file = File::open(path)?;
        let mut reader = BufReader::new(file);
        let mut magic = [0u8; 4];
        reader.read_exact(&mut magic)?;
        if &magic != RECORDING_MAGIC {
            return Err(StoreError::Decrypt);
        }
        let mut out = Vec::new();
        let mut seq = 0u64;
        loop {
            let mut len_buf = [0u8; 4];
            match reader.read_exact(&mut len_buf) {
                Ok(()) => {}
                Err(error) if error.kind() == io::ErrorKind::UnexpectedEof => break,
                Err(error) => return Err(StoreError::Io(error)),
            }
            let len = u32::from_be_bytes(len_buf) as usize;
            if !(12 + 16..=RECORDING_CHUNK + 12 + 16).contains(&len) {
                return Err(StoreError::Decrypt);
            }
            let mut sealed = vec![0u8; len];
            reader.read_exact(&mut sealed)?;
            let plain = open_recording_chunk(&self.key, id, seq, &sealed)?;
            if (out.len() as u64).saturating_add(plain.len() as u64) > MAX_RECORDING_BYTES {
                return Err(StoreError::Corrupt(
                    "recording exceeds the stored size limit".to_owned(),
                ));
            }
            out.extend_from_slice(&plain);
            seq += 1;
        }
        Ok(out)
    }

    pub fn remove(&self, id: &str) -> Result<(), StoreError> {
        let path = self.file_for(id)?;
        match fs::remove_file(path) {
            Ok(()) => Ok(()),
            Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(error) => Err(StoreError::Io(error)),
        }
    }

    pub fn clear(&self) -> Result<(), StoreError> {
        match fs::remove_dir_all(&self.dir) {
            Ok(()) => Ok(()),
            Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(error) => Err(StoreError::Io(error)),
        }
    }
}

impl RecordingWriter {
    pub fn append(&mut self, chunk: &[u8]) -> Result<(), StoreError> {
        let Some(file) = self.file.as_mut() else {
            return Err(StoreError::Corrupt("recording writer finished".to_owned()));
        };
        for part in chunk.chunks(RECORDING_CHUNK) {
            let sealed = seal_recording_chunk(&self.store.key, &self.id, self.seq, part)?;
            let len = u32::try_from(sealed.len())
                .map_err(|_| StoreError::Corrupt("recording chunk too large".to_owned()))?;
            file.write_all(&len.to_be_bytes())?;
            file.write_all(&sealed)?;
            self.seq += 1;
            self.bytes_written += part.len() as u64;
        }
        Ok(())
    }

    pub fn bytes_written(&self) -> u64 {
        self.bytes_written
    }

    pub fn finish(mut self) -> Result<(String, u64), StoreError> {
        let Some(mut file) = self.file.take() else {
            return Err(StoreError::Corrupt("recording writer finished".to_owned()));
        };
        file.flush()?;
        file.get_ref().sync_all()?;
        drop(file);
        let final_path = self.store.file_for(&self.id)?;
        fs::rename(&self.path, final_path)?;
        self.finished = true;
        Ok((self.id.clone(), self.bytes_written))
    }

    pub fn abort(mut self) {
        self.file = None;
        let _ = fs::remove_file(&self.path);
        self.finished = true;
    }
}

impl Drop for RecordingWriter {
    fn drop(&mut self) {
        if !self.finished {
            self.file = None;
            let _ = fs::remove_file(&self.path);
        }
    }
}

fn recording_aad(id: &str, seq: u64) -> Vec<u8> {
    format!("ezcall:v1:recording:{id}:{seq}").into_bytes()
}

fn seal_recording_chunk(
    key: &[u8; 32],
    id: &str,
    seq: u64,
    plain: &[u8],
) -> Result<Vec<u8>, StoreError> {
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| StoreError::Crypto)?;
    let mut nonce = [0u8; 12];
    rand::rngs::OsRng.fill_bytes(&mut nonce);
    let aad = recording_aad(id, seq);
    let ciphertext = cipher
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: plain,
                aad: &aad,
            },
        )
        .map_err(|_| StoreError::Crypto)?;
    let mut out = Vec::with_capacity(12 + ciphertext.len());
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&ciphertext);
    Ok(out)
}

fn open_recording_chunk(
    key: &[u8; 32],
    id: &str,
    seq: u64,
    sealed: &[u8],
) -> Result<Vec<u8>, StoreError> {
    if sealed.len() < 12 + 16 {
        return Err(StoreError::Decrypt);
    }
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| StoreError::Crypto)?;
    let nonce = &sealed[..12];
    let aad = recording_aad(id, seq);
    cipher
        .decrypt(
            Nonce::from_slice(nonce),
            Payload {
                msg: &sealed[12..],
                aad: &aad,
            },
        )
        .map_err(|_| StoreError::Decrypt)
}

#[derive(Clone)]
struct FieldCipher {
    key: [u8; 32],
}

impl FieldCipher {
    fn new(key: &[u8; 32]) -> Self {
        Self { key: *key }
    }

    fn aad(table: &str, column: &str, row_id: &str) -> Vec<u8> {
        format!("ezcall:v1:{table}:{column}:{row_id}").into_bytes()
    }

    fn seal(
        &self,
        table: &str,
        column: &str,
        row_id: &str,
        plain: &str,
    ) -> Result<Vec<u8>, StoreError> {
        let cipher = Aes256Gcm::new_from_slice(&self.key).map_err(|_| StoreError::Crypto)?;
        let mut nonce = [0u8; 12];
        rand::rngs::OsRng.fill_bytes(&mut nonce);
        let aad = Self::aad(table, column, row_id);
        let ciphertext = cipher
            .encrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: plain.as_bytes(),
                    aad: &aad,
                },
            )
            .map_err(|_| StoreError::Crypto)?;
        let mut out = Vec::with_capacity(12 + ciphertext.len());
        out.extend_from_slice(&nonce);
        out.extend_from_slice(&ciphertext);
        Ok(out)
    }

    fn open(
        &self,
        table: &str,
        column: &str,
        row_id: &str,
        blob: &[u8],
    ) -> Result<String, StoreError> {
        if blob.len() < 12 + 16 {
            return Err(StoreError::Decrypt);
        }
        let cipher = Aes256Gcm::new_from_slice(&self.key).map_err(|_| StoreError::Crypto)?;
        let nonce = &blob[..12];
        let aad = Self::aad(table, column, row_id);
        let plain = cipher
            .decrypt(
                Nonce::from_slice(nonce),
                Payload {
                    msg: &blob[12..],
                    aad: &aad,
                },
            )
            .map_err(|_| StoreError::Decrypt)?;
        String::from_utf8(plain).map_err(|_| StoreError::Decrypt)
    }
}

impl Drop for FieldCipher {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

pub struct Vault {
    conn: Connection,
    cipher: FieldCipher,
    recording_store: RecordingStore,
}

impl std::fmt::Debug for Vault {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Vault").finish_non_exhaustive()
    }
}

impl Vault {
    pub fn open(path: impl AsRef<Path>, key: &[u8; 32]) -> Result<Self, StoreError> {
        let path = path.as_ref();
        let recording_dir = path.with_extension("recordings");
        Self::open_with_recordings(path, key, recording_dir)
    }

    pub fn open_with_recordings(
        path: impl AsRef<Path>,
        key: &[u8; 32],
        recording_dir: impl Into<PathBuf>,
    ) -> Result<Self, StoreError> {
        let conn = Connection::open(path)?;
        Self::init(conn, key, recording_dir.into())
    }

    pub fn open_in_memory(key: &[u8; 32]) -> Result<Self, StoreError> {
        let conn = Connection::open_in_memory()?;
        let dir = std::env::temp_dir().join(format!("ezcall-recordings-{}", uuid::Uuid::new_v4()));
        Self::init(conn, key, dir)
    }

    fn init(conn: Connection, key: &[u8; 32], recording_dir: PathBuf) -> Result<Self, StoreError> {
        conn.execute_batch(
            r#"
            PRAGMA foreign_keys = ON;
            PRAGMA secure_delete = ON;
            CREATE TABLE IF NOT EXISTS meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS messages (
                id TEXT PRIMARY KEY,
                address_enc BLOB NOT NULL,
                body_enc BLOB NOT NULL,
                date INTEGER NOT NULL,
                direction TEXT NOT NULL,
                row INTEGER,
                read INTEGER,
                confirmed_request TEXT,
                guard_decision TEXT,
                guard_category TEXT,
                guard_score INTEGER,
                guard_reasons TEXT
            );
            CREATE INDEX IF NOT EXISTS messages_date_idx ON messages(date DESC);
            CREATE INDEX IF NOT EXISTS messages_row_idx ON messages(row);
            CREATE TABLE IF NOT EXISTS contacts (
                id TEXT PRIMARY KEY,
                name_enc BLOB NOT NULL,
                numbers_enc BLOB NOT NULL,
                contact_key TEXT,
                revision TEXT,
                photo_enc BLOB
            );
            CREATE TABLE IF NOT EXISTS calls (
                id TEXT PRIMARY KEY,
                address_enc BLOB NOT NULL,
                date INTEGER NOT NULL,
                state TEXT NOT NULL,
                kind TEXT,
                sim INTEGER,
                control_offered INTEGER,
                duration INTEGER,
                owner TEXT,
                hold INTEGER,
                take INTEGER,
                incoming INTEGER
            );
            CREATE TABLE IF NOT EXISTS imported_calls (
                id TEXT PRIMARY KEY,
                address_enc BLOB NOT NULL,
                date INTEGER NOT NULL,
                state TEXT NOT NULL,
                kind TEXT,
                sim INTEGER,
                control_offered INTEGER,
                duration INTEGER,
                owner TEXT,
                hold INTEGER,
                take INTEGER,
                incoming INTEGER
            );
            CREATE INDEX IF NOT EXISTS imported_calls_date_idx ON imported_calls(date DESC);
            CREATE TABLE IF NOT EXISTS sms_read (
                id TEXT PRIMARY KEY,
                read INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS sms_pending (id TEXT PRIMARY KEY);
            CREATE TABLE IF NOT EXISTS sms_deleted (id TEXT PRIMARY KEY);
            CREATE TABLE IF NOT EXISTS sms_starred (id TEXT PRIMARY KEY);
            CREATE TABLE IF NOT EXISTS sms_deleted_rows (
                id TEXT NOT NULL,
                row INTEGER NOT NULL,
                PRIMARY KEY (id, row)
            );
            "#,
        )?;
        Ok(Self {
            conn,
            cipher: FieldCipher::new(key),
            recording_store: RecordingStore::new(recording_dir, *key),
        })
    }

    pub fn recording_store(&self) -> RecordingStore {
        self.recording_store.clone()
    }

    fn meta_get(&self, key: &str) -> Result<Option<String>, StoreError> {
        Ok(self
            .conn
            .query_row(
                "SELECT value FROM meta WHERE key = ?1",
                params![key],
                |row| row.get::<_, String>(0),
            )
            .optional()?)
    }

    fn meta_set(tx: &Transaction<'_>, key: &str, value: Option<&str>) -> Result<(), StoreError> {
        match value {
            Some(value) => {
                tx.execute(
                    "INSERT INTO meta(key, value) VALUES (?1, ?2) \
                     ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                    params![key, value],
                )?;
            }
            None => {
                tx.execute("DELETE FROM meta WHERE key = ?1", params![key])?;
            }
        }
        Ok(())
    }

    pub fn load(&self) -> Result<ReceiverData, StoreError> {
        let mut data = ReceiverData {
            country: self.meta_get("country")?.unwrap_or_default(),
            sms_cursor: self
                .meta_get("sms_cursor")?
                .and_then(|value| SmsCursor::decode(&value)),
            contacts_version: self.meta_get("contacts_version")?,
            call_history_version: self.meta_get("call_history_version")?,
            sms_workflow: self.meta_get("sms_workflow")?.as_deref() == Some("1"),
            sms_import_complete: self.meta_get("sms_import_complete")?.as_deref() == Some("1"),
            last_synced_at: self
                .meta_get("last_synced_at")?
                .and_then(|value| value.parse::<i64>().ok()),
            ..ReceiverData::default()
        };

        let mut stmt = self.conn.prepare(
            "SELECT id, address_enc, body_enc, date, direction, row, read, confirmed_request, \
             guard_decision, guard_category, guard_score, guard_reasons FROM messages",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, Vec<u8>>(1)?,
                row.get::<_, Vec<u8>>(2)?,
                row.get::<_, i64>(3)?,
                row.get::<_, String>(4)?,
                row.get::<_, Option<i64>>(5)?,
                row.get::<_, Option<i64>>(6)?,
                row.get::<_, Option<String>>(7)?,
                row.get::<_, Option<String>>(8)?,
                row.get::<_, Option<String>>(9)?,
                row.get::<_, Option<i64>>(10)?,
                row.get::<_, Option<String>>(11)?,
            ))
        })?;
        for row in rows {
            let (
                id,
                address_enc,
                body_enc,
                date,
                direction,
                sms_row,
                read,
                confirmed_request,
                guard_decision,
                guard_category,
                guard_score,
                guard_reasons,
            ) = row?;
            let address = self.cipher.open("messages", "address", &id, &address_enc)?;
            let body = self.cipher.open("messages", "body", &id, &body_enc)?;
            let direction = Direction::parse(&direction)
                .ok_or_else(|| StoreError::Corrupt("invalid message direction".to_owned()))?;
            data.messages.push(ReceivedSms {
                id,
                address,
                body,
                date,
                direction,
                row: sms_row,
                read: read.map(|v| v != 0),
                confirmed_request,
                guard_decision,
                guard_category,
                guard_score,
                guard_reasons,
            });
        }
        data.messages
            .sort_by(|a, b| b.date.cmp(&a.date).then_with(|| a.id.cmp(&b.id)));

        let mut stmt = self.conn.prepare(
            "SELECT id, name_enc, numbers_enc, contact_key, revision, photo_enc FROM contacts",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, Vec<u8>>(1)?,
                row.get::<_, Vec<u8>>(2)?,
                row.get::<_, Option<String>>(3)?,
                row.get::<_, Option<String>>(4)?,
                row.get::<_, Option<Vec<u8>>>(5)?,
            ))
        })?;
        for row in rows {
            let (id, name_enc, numbers_enc, contact_key, revision, photo_enc) = row?;
            let name = self.cipher.open("contacts", "name", &id, &name_enc)?;
            let numbers_json = self.cipher.open("contacts", "numbers", &id, &numbers_enc)?;
            let numbers: Vec<String> = serde_json::from_str(&numbers_json)
                .map_err(|_| StoreError::Corrupt("invalid contact numbers".to_owned()))?;
            let photo = match photo_enc {
                Some(blob) => Some(self.cipher.open("contacts", "photo", &id, &blob)?),
                None => None,
            };
            data.contacts.push(ReceivedContact {
                id,
                name,
                numbers,
                contact_key,
                revision,
                photo,
            });
        }
        crate::model::sort_contacts(&mut data.contacts);

        for (table, imported) in [("calls", false), ("imported_calls", true)] {
            let mut stmt = self.conn.prepare(&format!(
                "SELECT id, address_enc, date, state, kind, sim, control_offered, duration, \
                 owner, hold, take, incoming FROM {table}"
            ))?;
            let rows = stmt.query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, Vec<u8>>(1)?,
                    row.get::<_, i64>(2)?,
                    row.get::<_, String>(3)?,
                    row.get::<_, Option<String>>(4)?,
                    row.get::<_, Option<i64>>(5)?,
                    row.get::<_, Option<i64>>(6)?,
                    row.get::<_, Option<i64>>(7)?,
                    row.get::<_, Option<String>>(8)?,
                    row.get::<_, Option<i64>>(9)?,
                    row.get::<_, Option<i64>>(10)?,
                    row.get::<_, Option<i64>>(11)?,
                ))
            })?;
            for row in rows {
                let (
                    id,
                    address_enc,
                    date,
                    state,
                    kind,
                    sim,
                    control_offered,
                    duration,
                    owner,
                    hold,
                    take,
                    incoming,
                ) = row?;
                let address = self.cipher.open(table, "address", &id, &address_enc)?;
                let state = crate::model::CallState::parse(&state)
                    .ok_or_else(|| StoreError::Corrupt("invalid call state".to_owned()))?;
                let kind = kind.and_then(|value| crate::model::CallKind::parse_upper(&value));
                let control = owner.map(|owner| crate::model::RemoteCallControl {
                    owner,
                    hold: hold.unwrap_or(0) != 0,
                    take: take.unwrap_or(0) != 0,
                    incoming: incoming.unwrap_or(0) != 0,
                });
                let call = ReceivedCall {
                    id,
                    address,
                    date,
                    state,
                    kind,
                    control,
                    sim,
                    control_offered: control_offered.map(|v| v != 0),
                    duration,
                };
                if imported {
                    data.imported_calls.push(call);
                } else {
                    data.calls.push(call);
                }
            }
        }
        data.calls
            .sort_by(|a, b| b.date.cmp(&a.date).then_with(|| a.id.cmp(&b.id)));
        data.imported_calls
            .sort_by(|a, b| b.date.cmp(&a.date).then_with(|| a.id.cmp(&b.id)));

        let mut local = SmsLocal::default();
        let mut stmt = self.conn.prepare("SELECT id, read FROM sms_read")?;
        let rows = stmt.query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?))
        })?;
        for row in rows {
            let (id, read) = row?;
            local.read.insert(id, read != 0);
        }
        for (table, target) in [
            ("sms_pending", &mut local.pending as &mut BTreeSet<String>),
            ("sms_deleted", &mut local.deleted as &mut BTreeSet<String>),
            ("sms_starred", &mut local.starred as &mut BTreeSet<String>),
        ] {
            let mut stmt = self.conn.prepare(&format!("SELECT id FROM {table}"))?;
            let rows = stmt.query_map([], |row| row.get::<_, String>(0))?;
            for row in rows {
                target.insert(row?);
            }
        }
        let mut stmt = self.conn.prepare("SELECT id, row FROM sms_deleted_rows")?;
        let rows = stmt.query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?))
        })?;
        let mut deleted_rows: BTreeMap<String, BTreeSet<i64>> = BTreeMap::new();
        for row in rows {
            let (id, sms_row) = row?;
            deleted_rows.entry(id).or_default().insert(sms_row);
        }
        local.deleted_rows = deleted_rows;
        local.mirror_read = self.meta_get("sms_mirror_read")?.as_deref() == Some("1");
        local.read_generation = self.meta_get("sms_read_generation")?;
        data.sms_local = local;
        Ok(data)
    }

    /// Replace the whole stored snapshot inside one SQLite transaction.
    pub fn save_all(&mut self, data: &ReceiverData) -> Result<(), StoreError> {
        let tx = self.conn.transaction()?;
        tx.execute("DELETE FROM messages", [])?;
        tx.execute("DELETE FROM contacts", [])?;
        tx.execute("DELETE FROM calls", [])?;
        tx.execute("DELETE FROM imported_calls", [])?;
        tx.execute("DELETE FROM sms_read", [])?;
        tx.execute("DELETE FROM sms_pending", [])?;
        tx.execute("DELETE FROM sms_deleted", [])?;
        tx.execute("DELETE FROM sms_starred", [])?;
        tx.execute("DELETE FROM sms_deleted_rows", [])?;

        for sms in &data.messages {
            let address = self
                .cipher
                .seal("messages", "address", &sms.id, &sms.address)?;
            let body = self.cipher.seal("messages", "body", &sms.id, &sms.body)?;
            tx.execute(
                "INSERT INTO messages(id, address_enc, body_enc, date, direction, row, read, \
                 confirmed_request, guard_decision, guard_category, guard_score, guard_reasons) \
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)",
                params![
                    sms.id,
                    address,
                    body,
                    sms.date,
                    sms.direction.as_str(),
                    sms.row,
                    sms.read.map(i64::from),
                    sms.confirmed_request,
                    sms.guard_decision,
                    sms.guard_category,
                    sms.guard_score,
                    sms.guard_reasons,
                ],
            )?;
        }
        for contact in &data.contacts {
            let name = self
                .cipher
                .seal("contacts", "name", &contact.id, &contact.name)?;
            let numbers_json = serde_json::to_string(&contact.numbers)
                .map_err(|_| StoreError::Corrupt("contact numbers".to_owned()))?;
            let numbers = self
                .cipher
                .seal("contacts", "numbers", &contact.id, &numbers_json)?;
            let photo = match &contact.photo {
                Some(photo) => Some(self.cipher.seal("contacts", "photo", &contact.id, photo)?),
                None => None,
            };
            tx.execute(
                "INSERT INTO contacts(id, name_enc, numbers_enc, contact_key, revision, photo_enc) \
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                params![
                    contact.id,
                    name,
                    numbers,
                    contact.contact_key,
                    contact.revision,
                    photo,
                ],
            )?;
        }
        for (table, calls) in [
            ("calls", &data.calls),
            ("imported_calls", &data.imported_calls),
        ] {
            for call in calls {
                let address = self
                    .cipher
                    .seal(table, "address", &call.id, &call.address)?;
                let control = call.control.as_ref();
                tx.execute(
                    &format!(
                        "INSERT INTO {table}(id, address_enc, date, state, kind, sim, control_offered, \
                         duration, owner, hold, take, incoming) \
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)"
                    ),
                    params![
                        call.id,
                        address,
                        call.date,
                        if table == "calls" { "ended" } else { call.state.as_str() },
                        call.kind.map(|kind| kind.as_upper()),
                        call.sim,
                        call.control_offered.map(i64::from),
                        call.duration,
                        control.map(|c| c.owner.clone()),
                        control.map(|c| i64::from(c.hold)),
                        control.map(|c| i64::from(c.take)),
                        control.map(|c| i64::from(c.incoming)),
                    ],
                )?;
            }
        }
        for (id, read) in &data.sms_local.read {
            tx.execute(
                "INSERT INTO sms_read(id, read) VALUES (?1, ?2)",
                params![id, i64::from(*read)],
            )?;
        }
        for (table, set) in [
            ("sms_pending", &data.sms_local.pending),
            ("sms_deleted", &data.sms_local.deleted),
            ("sms_starred", &data.sms_local.starred),
        ] {
            for id in set {
                tx.execute(&format!("INSERT INTO {table}(id) VALUES (?1)"), params![id])?;
            }
        }
        for (id, rows) in &data.sms_local.deleted_rows {
            for row in rows {
                tx.execute(
                    "INSERT INTO sms_deleted_rows(id, row) VALUES (?1, ?2)",
                    params![id, row],
                )?;
            }
        }
        let meta_pairs: Vec<(&str, Option<String>)> = vec![
            (
                "country",
                (!data.country.is_empty()).then(|| data.country.clone()),
            ),
            ("sms_cursor", data.sms_cursor.map(SmsCursor::encode)),
            ("contacts_version", data.contacts_version.clone()),
            ("call_history_version", data.call_history_version.clone()),
            ("sms_workflow", data.sms_workflow.then(|| "1".to_owned())),
            (
                "sms_import_complete",
                data.sms_import_complete.then(|| "1".to_owned()),
            ),
            (
                "last_synced_at",
                data.last_synced_at.map(|value| value.to_string()),
            ),
            (
                "sms_mirror_read",
                data.sms_local.mirror_read.then(|| "1".to_owned()),
            ),
            (
                "sms_read_generation",
                data.sms_local.read_generation.clone(),
            ),
        ];
        for (key, value) in meta_pairs {
            Self::meta_set(&tx, key, value.as_deref())?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn clear_all(&mut self) -> Result<(), StoreError> {
        let tx = self.conn.transaction()?;
        for table in [
            "meta",
            "messages",
            "contacts",
            "calls",
            "imported_calls",
            "sms_read",
            "sms_pending",
            "sms_deleted",
            "sms_starred",
            "sms_deleted_rows",
        ] {
            tx.execute(&format!("DELETE FROM {table}"), [])?;
        }
        tx.commit()?;
        self.recording_store.clear()?;
        Ok(())
    }

    pub fn persist_pending_sms(&mut self, request_id: Option<&str>) -> Result<(), StoreError> {
        Self::meta_set_raw(&self.conn, "pending_sms", request_id)?;
        Ok(())
    }

    pub fn pending_sms(&self) -> Result<Option<String>, StoreError> {
        Ok(self
            .meta_get("pending_sms")?
            .filter(|id| crate::model::is_canonical_uuid(id)))
    }

    fn meta_set_raw(conn: &Connection, key: &str, value: Option<&str>) -> Result<(), StoreError> {
        match value {
            Some(value) => {
                conn.execute(
                    "INSERT INTO meta(key, value) VALUES (?1, ?2) \
                     ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                    params![key, value],
                )?;
            }
            None => {
                conn.execute("DELETE FROM meta WHERE key = ?1", params![key])?;
            }
        }
        Ok(())
    }
}

/// Compatibility helpers for parsing JSON rows stored in tests or external
/// tools; main vault read/write uses the typed rows above.
#[allow(dead_code)]
fn parse_stored_sms(value: &serde_json::Value) -> Option<ReceivedSms> {
    parse_sms(value)
}

#[allow(dead_code)]
fn parse_stored_contact(value: &serde_json::Value) -> Option<ReceivedContact> {
    parse_contact(value)
}

#[allow(dead_code)]
fn parse_stored_call(value: &serde_json::Value) -> Option<ReceivedCall> {
    parse_call(value, true)
}

/// Zeroize the vault key bytes held in a buffer helper for callers.
pub fn key_buffer(key: [u8; 32]) -> Zeroizing<[u8; 32]> {
    Zeroizing::new(key)
}
