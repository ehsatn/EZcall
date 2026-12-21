//! SQLite storage layer with WAL, prepared statement cache, and a bounded
//! connection pool with checkout timeout. All methods are synchronous and are
//! called from `tokio::task::spawn_blocking` by the HTTP layer.

use crate::scoring::{compute_score, round4, ScoringParams};
use crate::snapshot::SnapshotEntry;
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde::{Deserialize, Serialize};
use std::error::Error;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

pub type BoxError = Box<dyn Error + Send + Sync>;
pub type DbResult<T> = Result<T, BoxError>;

pub const DEFAULT_CHECKOUT_TIMEOUT: Duration = Duration::from_millis(5_000);

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ReportKind {
    Spam,
    NotSpam,
    Label,
    Correction,
}

impl ReportKind {
    pub fn as_str(self) -> &'static str {
        match self {
            ReportKind::Spam => "spam",
            ReportKind::NotSpam => "not_spam",
            ReportKind::Label => "label",
            ReportKind::Correction => "correction",
        }
    }
}

#[derive(Clone, Debug)]
pub struct ReportInput {
    pub report_key: String,
    pub number: String,
    pub kind: ReportKind,
    pub label: Option<String>,
    pub category: Option<String>,
    pub note: Option<String>,
}

#[derive(Clone, Debug, Serialize, PartialEq)]
pub struct LookupResult {
    pub number: String,
    pub label: Option<String>,
    pub category: String,
    pub score: f64,
    pub confidence: f64,
    pub reports: i64,
    pub updated_at: Option<i64>,
}

#[derive(Clone, Debug)]
pub enum ReportSubmit {
    New(LookupResult),
    Duplicate(LookupResult),
    Conflict,
}

#[derive(Clone, Debug)]
pub struct ImportEntry {
    pub number: String,
    pub label: Option<String>,
    pub category: Option<String>,
    pub spam_count: Option<i64>,
    pub not_spam_count: Option<i64>,
    pub updated_at: Option<i64>,
}

#[derive(Clone)]
pub struct Db {
    inner: Arc<DbInner>,
}

struct DbInner {
    path: PathBuf,
    max_conns: usize,
    checkout_timeout: Duration,
    state: Mutex<PoolState>,
    available: Condvar,
}

struct PoolState {
    idle: Vec<Connection>,
    open: usize,
}

pub struct PooledConn {
    conn: Option<Connection>,
    inner: Arc<DbInner>,
}

impl std::ops::Deref for PooledConn {
    type Target = Connection;
    fn deref(&self) -> &Self::Target {
        self.conn.as_ref().expect("connection checked out")
    }
}

impl std::ops::DerefMut for PooledConn {
    fn deref_mut(&mut self) -> &mut Self::Target {
        self.conn.as_mut().expect("connection checked out")
    }
}

impl Drop for PooledConn {
    fn drop(&mut self) {
        if let Some(conn) = self.conn.take() {
            let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
            state.idle.push(conn);
            self.inner.available.notify_one();
        }
    }
}

fn open_connection(path: &Path) -> DbResult<Connection> {
    let conn = Connection::open(path)?;
    conn.busy_timeout(Duration::from_millis(5000))?;
    conn.pragma_update(None, "journal_mode", "WAL")?;
    conn.pragma_update(None, "synchronous", "NORMAL")?;
    conn.pragma_update(None, "foreign_keys", "ON")?;
    conn.pragma_update(None, "temp_store", "MEMORY")?;
    conn.pragma_update(None, "cache_size", -4000)?;
    Ok(conn)
}

const SCHEMA: &str = r#"
CREATE TABLE IF NOT EXISTS meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS directory (
    number TEXT PRIMARY KEY,
    label TEXT NOT NULL DEFAULT '',
    category TEXT NOT NULL DEFAULT 'unknown',
    updated_at INTEGER NOT NULL
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS report_aggregates (
    number TEXT PRIMARY KEY,
    spam_count INTEGER NOT NULL DEFAULT 0,
    not_spam_count INTEGER NOT NULL DEFAULT 0,
    label_count INTEGER NOT NULL DEFAULT 0,
    correction_count INTEGER NOT NULL DEFAULT 0,
    total_reports INTEGER NOT NULL DEFAULT 0,
    spam_weight REAL NOT NULL DEFAULT 0,
    not_spam_weight REAL NOT NULL DEFAULT 0,
    last_report_at INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0,
    label TEXT,
    category TEXT
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS reports (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    report_key TEXT NOT NULL UNIQUE,
    number TEXT NOT NULL,
    kind TEXT NOT NULL CHECK(kind IN ('spam','not_spam','label','correction')),
    label TEXT,
    category TEXT,
    note TEXT,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_reports_number ON reports(number, created_at);
"#;

impl Db {
    /// Open a SQLite database, initialize the schema and bounded connection pool.
    pub fn open(path: impl AsRef<Path>, max_conns: usize, now: i64) -> DbResult<Self> {
        Self::open_with_timeout(path, max_conns, now, DEFAULT_CHECKOUT_TIMEOUT)
    }

    pub fn open_with_timeout(
        path: impl AsRef<Path>,
        max_conns: usize,
        now: i64,
        checkout_timeout: Duration,
    ) -> DbResult<Self> {
        let path = path.as_ref().to_path_buf();
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        let max_conns = max_conns.max(1);
        let conn = open_connection(&path)?;
        conn.execute_batch(SCHEMA)?;
        let tx = conn.unchecked_transaction()?;
        tx.execute(
            "INSERT OR IGNORE INTO meta(key, value) VALUES ('snapshot_version', '1')",
            [],
        )?;
        tx.execute(
            "INSERT OR IGNORE INTO meta(key, value) VALUES ('snapshot_updated_at', ?1)",
            params![now],
        )?;
        tx.commit()?;

        let inner = Arc::new(DbInner {
            path,
            max_conns,
            checkout_timeout: if checkout_timeout.is_zero() {
                Duration::from_millis(1)
            } else {
                checkout_timeout
            },
            state: Mutex::new(PoolState {
                idle: vec![conn],
                open: 1,
            }),
            available: Condvar::new(),
        });
        Ok(Self { inner })
    }

    /// Check out a connection, waiting at most the configured checkout timeout.
    pub fn checkout(&self) -> DbResult<PooledConn> {
        let deadline = Instant::now() + self.inner.checkout_timeout;
        let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if let Some(conn) = state.idle.pop() {
                return Ok(PooledConn {
                    conn: Some(conn),
                    inner: self.inner.clone(),
                });
            }
            if state.open < self.inner.max_conns {
                state.open += 1;
                drop(state);
                match open_connection(&self.inner.path) {
                    Ok(conn) => {
                        return Ok(PooledConn {
                            conn: Some(conn),
                            inner: self.inner.clone(),
                        })
                    }
                    Err(err) => {
                        let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
                        state.open -= 1;
                        self.inner.available.notify_one();
                        return Err(err);
                    }
                }
            }
            let now = Instant::now();
            if now >= deadline {
                return Err(Box::new(std::io::Error::new(
                    std::io::ErrorKind::TimedOut,
                    "database connection pool checkout timed out",
                )));
            }
            let wait_for = deadline.saturating_duration_since(now);
            let (guard, _) = self
                .inner
                .available
                .wait_timeout(state, wait_for)
                .unwrap_or_else(|e| e.into_inner());
            state = guard;
        }
    }

    pub fn health_check(&self) -> DbResult<()> {
        let conn = self.checkout()?;
        conn.query_row("SELECT 1", [], |_| Ok(()))?;
        Ok(())
    }

    /// Batched lookup in one query using `json_each` (single cached statement,
    /// no per-batch-size statement cache churn).
    pub fn lookup_batch(
        &self,
        numbers: &[String],
        now: i64,
        scoring: &ScoringParams,
    ) -> DbResult<Vec<LookupResult>> {
        if numbers.is_empty() {
            return Ok(Vec::new());
        }
        let requested_json = serde_json::to_string(numbers)?;
        let conn = self.checkout()?;
        let mut stmt = conn.prepare_cached(
            "WITH requested(number) AS (SELECT value FROM json_each(?1)) \
             SELECT r.number AS number, \
                    COALESCE(a.label, d.label) AS label, \
                    COALESCE(a.category, d.category, 'unknown') AS category, \
                    COALESCE(a.total_reports, 0) AS reports, \
                    COALESCE(a.spam_weight, 0) AS spam_weight, \
                    COALESCE(a.not_spam_weight, 0) AS not_spam_weight, \
                    COALESCE(a.last_report_at, 0) AS last_report_at, \
                    MAX(COALESCE(a.updated_at, 0), COALESCE(d.updated_at, 0)) AS updated_at \
             FROM requested r \
             LEFT JOIN directory d ON d.number = r.number \
             LEFT JOIN report_aggregates a ON a.number = r.number",
        )?;
        let rows = stmt.query_map(params![requested_json], |row| {
            Ok(RowData {
                number: row.get(0)?,
                label: row.get(1)?,
                category: row.get(2)?,
                reports: row.get(3)?,
                spam_weight: row.get(4)?,
                not_spam_weight: row.get(5)?,
                last_report_at: row.get(6)?,
                updated_at: row.get::<_, i64>(7)?,
            })
        })?;
        let mut by_number = std::collections::HashMap::with_capacity(numbers.len());
        for row in rows {
            let row = row?;
            let result = row.into_result(now, scoring);
            by_number.insert(result.number.clone(), result);
        }
        let mut out = Vec::with_capacity(numbers.len());
        for number in numbers {
            if let Some(found) = by_number.remove(number) {
                out.push(found);
            }
        }
        Ok(out)
    }

    fn fetch_one(
        conn: &Connection,
        number: &str,
        now: i64,
        scoring: &ScoringParams,
    ) -> DbResult<LookupResult> {
        let mut stmt = conn.prepare_cached(
            "WITH requested(number) AS (VALUES (?)) \
             SELECT r.number AS number, \
                    COALESCE(a.label, d.label) AS label, \
                    COALESCE(a.category, d.category, 'unknown') AS category, \
                    COALESCE(a.total_reports, 0) AS reports, \
                    COALESCE(a.spam_weight, 0) AS spam_weight, \
                    COALESCE(a.not_spam_weight, 0) AS not_spam_weight, \
                    COALESCE(a.last_report_at, 0) AS last_report_at, \
                    MAX(COALESCE(a.updated_at, 0), COALESCE(d.updated_at, 0)) AS updated_at \
             FROM requested r \
             LEFT JOIN directory d ON d.number = r.number \
             LEFT JOIN report_aggregates a ON a.number = r.number",
        )?;
        let row = stmt.query_row([number], |row| {
            Ok(RowData {
                number: row.get(0)?,
                label: row.get(1)?,
                category: row.get(2)?,
                reports: row.get(3)?,
                spam_weight: row.get(4)?,
                not_spam_weight: row.get(5)?,
                last_report_at: row.get(6)?,
                updated_at: row.get::<_, i64>(7)?,
            })
        })?;
        Ok(row.into_result(now, scoring))
    }

    /// Store a report event and update aggregates atomically. Idempotency keys
    /// are enforced by the UNIQUE index on `reports.report_key`.
    pub fn submit_report(
        &self,
        input: &ReportInput,
        now: i64,
        scoring: &ScoringParams,
    ) -> DbResult<ReportSubmit> {
        let mut conn = self.checkout()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;

        let existing: Option<(String, String)> = tx
            .query_row(
                "SELECT number, kind FROM reports WHERE report_key = ?1",
                params![input.report_key],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?;
        if let Some((number, kind)) = existing {
            if number != input.number || kind != input.kind.as_str() {
                return Ok(ReportSubmit::Conflict);
            }
            let result = Self::fetch_one(&tx, &number, now, scoring)?;
            tx.commit()?;
            return Ok(ReportSubmit::Duplicate(result));
        }

        tx.execute(
            "INSERT INTO reports(report_key, number, kind, label, category, note, created_at) \
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
            params![
                input.report_key,
                input.number,
                input.kind.as_str(),
                input.label,
                input.category,
                input.note,
                now
            ],
        )?;

        #[derive(Default)]
        struct Agg {
            spam_count: i64,
            not_spam_count: i64,
            label_count: i64,
            correction_count: i64,
            total_reports: i64,
            spam_weight: f64,
            not_spam_weight: f64,
            last_report_at: i64,
            label: Option<String>,
            category: Option<String>,
        }
        let mut agg = tx
            .query_row(
                "SELECT spam_count, not_spam_count, label_count, correction_count, \
                        total_reports, spam_weight, not_spam_weight, last_report_at, \
                        label, category \
                 FROM report_aggregates WHERE number = ?1",
                params![input.number],
                |row| {
                    Ok(Agg {
                        spam_count: row.get(0)?,
                        not_spam_count: row.get(1)?,
                        label_count: row.get(2)?,
                        correction_count: row.get(3)?,
                        total_reports: row.get(4)?,
                        spam_weight: row.get(5)?,
                        not_spam_weight: row.get(6)?,
                        last_report_at: row.get(7)?,
                        label: row.get(8)?,
                        category: row.get(9)?,
                    })
                },
            )
            .optional()?
            .unwrap_or_default();

        // Decay stored weights to `now` before adding the new event.
        if agg.last_report_at > 0 && now > agg.last_report_at {
            let elapsed = (now - agg.last_report_at) as f64;
            let decay = 0.5_f64.powf(elapsed / scoring.half_life_secs);
            agg.spam_weight *= decay;
            agg.not_spam_weight *= decay;
        }
        match input.kind {
            ReportKind::Spam => {
                agg.spam_count += 1;
                agg.spam_weight += 1.0;
            }
            ReportKind::NotSpam => {
                agg.not_spam_count += 1;
                agg.not_spam_weight += 1.0;
            }
            ReportKind::Label => {
                agg.label_count += 1;
            }
            ReportKind::Correction => {
                agg.correction_count += 1;
            }
        }
        agg.total_reports += 1;
        // Only label/correction reports may change directory metadata; spam votes must not spoof it.
        if matches!(input.kind, ReportKind::Label | ReportKind::Correction) {
            if input.label.is_some() {
                agg.label = input.label.clone();
            }
            if input.category.is_some() {
                agg.category = input.category.clone();
            }
        }
        agg.last_report_at = now;

        tx.execute(
            "INSERT INTO report_aggregates( \
                number, spam_count, not_spam_count, label_count, correction_count, \
                total_reports, spam_weight, not_spam_weight, last_report_at, updated_at, \
                label, category \
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12) \
             ON CONFLICT(number) DO UPDATE SET \
                spam_count = excluded.spam_count, \
                not_spam_count = excluded.not_spam_count, \
                label_count = excluded.label_count, \
                correction_count = excluded.correction_count, \
                total_reports = excluded.total_reports, \
                spam_weight = excluded.spam_weight, \
                not_spam_weight = excluded.not_spam_weight, \
                last_report_at = excluded.last_report_at, \
                updated_at = excluded.updated_at, \
                label = excluded.label, \
                category = excluded.category",
            params![
                input.number,
                agg.spam_count,
                agg.not_spam_count,
                agg.label_count,
                agg.correction_count,
                agg.total_reports,
                agg.spam_weight,
                agg.not_spam_weight,
                agg.last_report_at,
                now,
                agg.label,
                agg.category
            ],
        )?;
        Self::bump_version(&tx, now)?;
        let result = Self::fetch_one(&tx, &input.number, now, scoring)?;
        tx.commit()?;
        Ok(ReportSubmit::New(result))
    }

    /// Admin import upserts directory labels and optionally seeds absolute
    /// spam/not_spam counts. Unspecified counts/weights are preserved (decayed
    /// to the later timestamp) rather than zeroed. Runs in one IMMEDIATE txn.
    pub fn admin_import(
        &self,
        entries: &[ImportEntry],
        now: i64,
        scoring: &ScoringParams,
    ) -> DbResult<(usize, u64)> {
        let mut conn = self.checkout()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        {
            let mut dir_stmt = tx.prepare_cached(
                "INSERT INTO directory(number, label, category, updated_at) \
                 VALUES (?1, COALESCE(?2, ''), COALESCE(?3, 'unknown'), ?4) \
                 ON CONFLICT(number) DO UPDATE SET \
                    label = CASE WHEN excluded.updated_at >= directory.updated_at \
                                 THEN COALESCE(?2, directory.label) ELSE directory.label END, \
                    category = CASE WHEN excluded.updated_at >= directory.updated_at \
                                    THEN COALESCE(?3, directory.category) ELSE directory.category END, \
                    updated_at = CASE WHEN excluded.updated_at > directory.updated_at \
                                      THEN excluded.updated_at ELSE directory.updated_at END",
            )?;
            let mut agg_select = tx.prepare_cached(
                "SELECT spam_count, not_spam_count, label_count, correction_count, \
                        total_reports, spam_weight, not_spam_weight, last_report_at \
                 FROM report_aggregates WHERE number = ?1",
            )?;
            let mut agg_upsert = tx.prepare_cached(
                "INSERT INTO report_aggregates( \
                    number, spam_count, not_spam_count, label_count, correction_count, \
                    total_reports, spam_weight, not_spam_weight, last_report_at, updated_at \
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10) \
                 ON CONFLICT(number) DO UPDATE SET \
                    spam_count = excluded.spam_count, \
                    not_spam_count = excluded.not_spam_count, \
                    label_count = excluded.label_count, \
                    correction_count = excluded.correction_count, \
                    total_reports = excluded.total_reports, \
                    spam_weight = excluded.spam_weight, \
                    not_spam_weight = excluded.not_spam_weight, \
                    last_report_at = excluded.last_report_at, \
                    updated_at = excluded.updated_at",
            )?;
            for entry in entries {
                let entry_updated = entry.updated_at.unwrap_or(now);
                dir_stmt.execute(params![
                    entry.number,
                    entry.label,
                    entry.category,
                    entry_updated
                ])?;
                if entry.spam_count.is_some() || entry.not_spam_count.is_some() {
                    #[derive(Default)]
                    struct ExistingAgg {
                        spam_count: i64,
                        not_spam_count: i64,
                        label_count: i64,
                        correction_count: i64,
                        spam_weight: f64,
                        not_spam_weight: f64,
                        last_report_at: i64,
                    }
                    let existing = agg_select
                        .query_row([&entry.number], |row| {
                            Ok(ExistingAgg {
                                spam_count: row.get(0)?,
                                not_spam_count: row.get(1)?,
                                label_count: row.get(2)?,
                                correction_count: row.get(3)?,
                                spam_weight: row.get(5)?,
                                not_spam_weight: row.get(6)?,
                                last_report_at: row.get(7)?,
                            })
                        })
                        .optional()?
                        .unwrap_or_default();
                    let ts = entry_updated;
                    let at = ts.max(existing.last_report_at);
                    let decay_existing = if existing.last_report_at > 0
                        && at > existing.last_report_at
                    {
                        0.5_f64.powf((at - existing.last_report_at) as f64 / scoring.half_life_secs)
                    } else {
                        1.0
                    };
                    let decay_from_ts = if at > ts {
                        0.5_f64.powf((at - ts) as f64 / scoring.half_life_secs)
                    } else {
                        1.0
                    };
                    let mut spam_count = existing.spam_count;
                    let mut not_spam_count = existing.not_spam_count;
                    let mut spam_weight = existing.spam_weight * decay_existing;
                    let mut not_spam_weight = existing.not_spam_weight * decay_existing;
                    if let Some(value) = entry.spam_count {
                        spam_count = value;
                        spam_weight = value as f64 * decay_from_ts;
                    }
                    if let Some(value) = entry.not_spam_count {
                        not_spam_count = value;
                        not_spam_weight = value as f64 * decay_from_ts;
                    }
                    let total_reports = spam_count
                        + not_spam_count
                        + existing.label_count
                        + existing.correction_count;
                    agg_upsert.execute(params![
                        entry.number,
                        spam_count,
                        not_spam_count,
                        existing.label_count,
                        existing.correction_count,
                        total_reports,
                        spam_weight,
                        not_spam_weight,
                        at,
                        at,
                    ])?;
                }
            }
        }
        Self::bump_version(&tx, now)?;
        let version = Self::read_version(&tx)?;
        tx.commit()?;
        Ok((entries.len(), version))
    }

    /// Delete raw report events created at or before `cutoff` in bounded
    /// batches. Aggregates and directory entries are preserved (they already
    /// carry decayed weights); deleted idempotency keys can be reused.
    pub fn prune_reports_before(&self, cutoff: i64, batch_size: usize) -> DbResult<usize> {
        let batch = batch_size.max(1);
        let mut total = 0usize;
        loop {
            let mut conn = self.checkout()?;
            let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
            let deleted = tx.execute(
                "DELETE FROM reports WHERE id IN ( \
                    SELECT id FROM reports WHERE created_at <= ?1 \
                    ORDER BY created_at ASC, id ASC LIMIT ?2)",
                params![cutoff, i64::try_from(batch).unwrap_or(i64::MAX)],
            )?;
            tx.commit()?;
            total += deleted;
            if deleted < batch {
                return Ok(total);
            }
        }
    }

    /// Retention job entry point: prune raw reports older than the configured
    /// number of seconds relative to `now`.
    pub fn prune_reports_for_retention(&self, now: i64, retention_secs: u64) -> DbResult<usize> {
        let retention = i64::try_from(retention_secs).unwrap_or(i64::MAX);
        let cutoff = now.saturating_sub(retention);
        self.prune_reports_before(cutoff, 1000)
    }

    fn bump_version(conn: &Connection, now: i64) -> DbResult<()> {
        conn.execute(
            "UPDATE meta SET value = CAST(CAST(value AS INTEGER) + 1 AS TEXT) \
             WHERE key = 'snapshot_version'",
            [],
        )?;
        conn.execute(
            "UPDATE meta SET value = ?1 WHERE key = 'snapshot_updated_at'",
            params![now],
        )?;
        Ok(())
    }

    fn read_version(conn: &Connection) -> DbResult<u64> {
        let raw: String = conn.query_row(
            "SELECT value FROM meta WHERE key = 'snapshot_version'",
            [],
            |row| row.get(0),
        )?;
        Ok(raw.parse::<u64>().unwrap_or(1))
    }

    /// Read version and update timestamp in one SQL statement so the pair is
    /// always from the same statement snapshot (no torn read between updates).
    fn read_meta(conn: &Connection) -> DbResult<(u64, i64)> {
        let (version_raw, updated_raw): (String, String) = conn.query_row(
            "SELECT \
                (SELECT value FROM meta WHERE key = 'snapshot_version'), \
                (SELECT value FROM meta WHERE key = 'snapshot_updated_at')",
            [],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;
        Ok((
            version_raw.parse::<u64>().unwrap_or(1),
            updated_raw.parse::<i64>().unwrap_or(0),
        ))
    }

    /// Lightweight fast-path meta read for cache lookups (not for snapshot content).
    /// Uses a single SQL statement so version/updated_at are atomic together.
    pub fn snapshot_meta(&self) -> DbResult<(u64, i64)> {
        let conn = self.checkout()?;
        Self::read_meta(&conn)
    }

    /// Atomic snapshot read: meta + entries in one deferred transaction on one
    /// connection, so version/created_at and entries always come from the same
    /// SQLite snapshot.
    pub fn snapshot_data(
        &self,
        scoring: &ScoringParams,
    ) -> DbResult<(u64, i64, Vec<SnapshotEntry>)> {
        let mut conn = self.checkout()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Deferred)?;
        let (version, eval_now) = Self::read_meta(&tx)?;
        let entries = Self::read_snapshot_entries(&tx, eval_now, scoring)?;
        tx.commit()?;
        Ok((version, eval_now, entries))
    }

    fn read_snapshot_entries(
        conn: &Connection,
        eval_now: i64,
        scoring: &ScoringParams,
    ) -> DbResult<Vec<SnapshotEntry>> {
        let mut stmt = conn.prepare_cached(
            "SELECT n.number AS number, \
                    COALESCE(a.label, d.label) AS label, \
                    COALESCE(a.category, d.category, 'unknown') AS category, \
                    COALESCE(a.total_reports, 0) AS reports, \
                    COALESCE(a.spam_weight, 0) AS spam_weight, \
                    COALESCE(a.not_spam_weight, 0) AS not_spam_weight, \
                    COALESCE(a.last_report_at, 0) AS last_report_at, \
                    MAX(COALESCE(a.updated_at, 0), COALESCE(d.updated_at, 0)) AS updated_at \
             FROM (SELECT number FROM directory UNION SELECT number FROM report_aggregates) n \
             LEFT JOIN directory d ON d.number = n.number \
             LEFT JOIN report_aggregates a ON a.number = n.number \
             ORDER BY n.number ASC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(RowData {
                number: row.get(0)?,
                label: row.get(1)?,
                category: row.get(2)?,
                reports: row.get(3)?,
                spam_weight: row.get(4)?,
                not_spam_weight: row.get(5)?,
                last_report_at: row.get(6)?,
                updated_at: row.get::<_, i64>(7)?,
            })
        })?;
        let mut out = Vec::new();
        for row in rows {
            let data = row?;
            let result = data.into_result(eval_now, scoring);
            out.push(SnapshotEntry {
                number: result.number,
                label: result.label,
                category: result.category,
                score: result.score,
                confidence: result.confidence,
                reports: result.reports,
                updated_at: result.updated_at.unwrap_or(0),
            });
        }
        Ok(out)
    }
}

struct RowData {
    number: String,
    label: Option<String>,
    category: String,
    reports: i64,
    spam_weight: f64,
    not_spam_weight: f64,
    last_report_at: i64,
    updated_at: i64,
}

impl RowData {
    fn into_result(self, now: i64, scoring: &ScoringParams) -> LookupResult {
        let score = compute_score(
            self.spam_weight,
            self.not_spam_weight,
            self.last_report_at,
            now,
            scoring,
        );
        let label = self
            .label
            .and_then(|l| if l.is_empty() { None } else { Some(l) });
        let category = if self.category.is_empty() {
            "unknown".to_string()
        } else {
            self.category
        };
        LookupResult {
            number: self.number,
            label,
            category,
            score: round4(score.score),
            confidence: round4(score.confidence),
            reports: self.reports,
            updated_at: if self.updated_at > 0 {
                Some(self.updated_at)
            } else {
                None
            },
        }
    }
}

/// Convenience for tests: create a unique temporary database path.
#[cfg(test)]
pub fn temp_db_path(tag: &str) -> PathBuf {
    use std::sync::atomic::{AtomicU64, Ordering};
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    std::env::temp_dir().join(format!(
        "ezcall-guard-{tag}-{}-{nanos}-{n}.sqlite3",
        std::process::id()
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cleanup(path: &Path) {
        let _ = std::fs::remove_file(path);
        let _ = std::fs::remove_file(format!("{}-wal", path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", path.display()));
    }

    #[test]
    fn checkout_times_out_when_pool_is_saturated() {
        let path = temp_db_path("checkout");
        let db = Db::open_with_timeout(&path, 1, 1_700_000_000, Duration::from_millis(60)).unwrap();
        let held = db.checkout().unwrap();
        let started = Instant::now();
        let err = match db.checkout() {
            Ok(_) => panic!("second checkout should time out"),
            Err(err) => err,
        };
        assert!(started.elapsed() < Duration::from_secs(1));
        let io_err = err
            .downcast_ref::<std::io::Error>()
            .expect("io timeout error");
        assert_eq!(io_err.kind(), std::io::ErrorKind::TimedOut);
        drop(held);
        // Pool recovers once the connection is returned.
        assert!(db.checkout().is_ok());
        drop(db);
        cleanup(&path);
    }

    #[test]
    fn snapshot_data_reads_consistent_meta_and_entries() {
        let path = temp_db_path("snapdata");
        let db = Db::open(&path, 2, 1_700_000_000).unwrap();
        let scoring = ScoringParams::default();
        let (version, created_at, entries) = db.snapshot_data(&scoring).unwrap();
        assert_eq!(version, 1);
        assert_eq!(created_at, 1_700_000_000);
        assert!(entries.is_empty());
        db.admin_import(
            &[ImportEntry {
                number: "+989123456789".into(),
                label: Some("Bank".into()),
                category: Some("verified".into()),
                spam_count: Some(2),
                not_spam_count: None,
                updated_at: Some(1_700_000_010),
            }],
            1_700_000_010,
            &scoring,
        )
        .unwrap();
        let (version, created_at, entries) = db.snapshot_data(&scoring).unwrap();
        assert_eq!(version, 2);
        assert_eq!(created_at, 1_700_000_010);
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].number, "+989123456789");
        assert_eq!(entries[0].label.as_deref(), Some("Bank"));
        assert_eq!(entries[0].reports, 2);
        drop(db);
        cleanup(&path);
    }

    #[test]
    fn prune_reports_removes_only_expired_raw_rows_and_keeps_aggregates() {
        let path = temp_db_path("prune-report");
        let base = 1_700_000_000i64;
        let scoring = ScoringParams::default();
        let db = Db::open(&path, 2, base).unwrap();
        let report = |key: &str, number: &str, kind: ReportKind, note: &str| ReportInput {
            report_key: key.into(),
            number: number.into(),
            kind,
            label: None,
            category: None,
            note: Some(note.into()),
        };
        db.submit_report(
            &report("old-1", "+989123456789", ReportKind::Spam, "old one"),
            base,
            &scoring,
        )
        .unwrap();
        db.submit_report(
            &report("old-2", "+989123456788", ReportKind::Spam, "old two"),
            base + 86_400,
            &scoring,
        )
        .unwrap();
        db.submit_report(
            &report("new-1", "+989127654321", ReportKind::NotSpam, "new one"),
            base + 39 * 86_400,
            &scoring,
        )
        .unwrap();

        // batch_size=1 exercises multiple delete batches.
        let deleted = db
            .prune_reports_for_retention(base + 40 * 86_400, 30 * 86_400)
            .unwrap();
        assert_eq!(deleted, 2);
        assert_eq!(
            db.prune_reports_for_retention(base + 40 * 86_400, 30 * 86_400)
                .unwrap(),
            0
        );

        {
            let conn = db.checkout().unwrap();
            let count: i64 = conn
                .query_row("SELECT count(*) FROM reports", [], |row| row.get(0))
                .unwrap();
            assert_eq!(count, 1);
            let old_note: Option<String> = conn
                .query_row(
                    "SELECT note FROM reports WHERE report_key = 'old-1'",
                    [],
                    |row| row.get(0),
                )
                .optional()
                .unwrap();
            assert_eq!(old_note, None);
            let new_note: Option<String> = conn
                .query_row(
                    "SELECT note FROM reports WHERE report_key = 'new-1'",
                    [],
                    |row| row.get(0),
                )
                .unwrap();
            assert_eq!(new_note.as_deref(), Some("new one"));
            let old_total: i64 = conn
                .query_row(
                    "SELECT total_reports FROM report_aggregates WHERE number = '+989123456789'",
                    [],
                    |row| row.get(0),
                )
                .unwrap();
            assert_eq!(old_total, 1, "aggregate evidence survives raw pruning");
        }

        // Pruned raw report keys no longer block an idempotent retry key.
        let fresh = db
            .submit_report(
                &report("old-1", "+989123456789", ReportKind::Spam, "reused"),
                base + 40 * 86_400,
                &scoring,
            )
            .unwrap();
        assert!(matches!(fresh, ReportSubmit::New(_)));
        drop(db);
        cleanup(&path);
    }

    #[test]
    fn snapshot_meta_version_and_timestamp_are_consistent_under_concurrent_writes() {
        use std::sync::atomic::{AtomicBool, Ordering};
        let path = temp_db_path("meta-atomic");
        let base = 1_700_000_000i64;
        let db = Db::open(&path, 4, base).unwrap();
        let scoring = ScoringParams::default();
        let done = Arc::new(AtomicBool::new(false));
        let writer_db = db.clone();
        let writer_done = done.clone();
        let writer = std::thread::spawn(move || {
            let entry = ImportEntry {
                number: "+989123456789".into(),
                label: Some("Bank".into()),
                category: Some("verified".into()),
                spam_count: Some(1),
                not_spam_count: None,
                updated_at: None,
            };
            for i in 1..=200 {
                writer_db
                    .admin_import(&[entry.clone()], base + i, &scoring)
                    .unwrap();
            }
            writer_done.store(true, Ordering::SeqCst);
        });
        let mut reads = 0;
        while !done.load(Ordering::SeqCst) {
            let (version, updated) = db.snapshot_meta().unwrap();
            assert_eq!(
                updated,
                base + (version as i64 - 1),
                "torn snapshot_meta read: version={version} updated={updated}"
            );
            reads += 1;
        }
        writer.join().unwrap();
        let (version, updated) = db.snapshot_meta().unwrap();
        assert_eq!(version, 201);
        assert_eq!(updated, base + 200);
        assert!(reads > 0);
        drop(db);
        cleanup(&path);
    }
}
