//! Core Ember: bookmark, riwayat, saran alamat, dan pemblokir iklan.
//!
//! `Store` berisi semua logika tanpa JNI supaya bisa diuji dengan `cargo test`;
//! fungsi `Java_com_example_ember_Core_*` di bawah hanya jembatan tipis.

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring};
use jni::JNIEnv;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeSet, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard};

const DEFAULT_BLOCKLIST: &[&str] = &[
    "doubleclick.net",
    "googlesyndication.com",
    "google-analytics.com",
    "googletagservices.com",
    "googleadservices.com",
    "adservice.google.com",
    "app-measurement.com",
    "applovin.com",
    "adjust.com",
    "appsflyer.com",
    "unityads.unity3d.com",
    "adcolony.com",
    "inmobi.com",
    "criteo.com",
    "taboola.com",
    "outbrain.com",
    "scorecardresearch.com",
    "quantserve.com",
    "amazon-adsystem.com",
];

const MAX_HISTORY: usize = 1500;

#[derive(Serialize, Deserialize, Clone)]
struct Bookmark {
    id: u64,
    url: String,
    title: String,
}

#[derive(Serialize, Deserialize, Default)]
struct BookmarkFile {
    next_id: u64,
    bookmarks: Vec<Bookmark>,
}

#[derive(Serialize, Deserialize, Clone)]
struct Visit {
    id: u64,
    url: String,
    title: String,
    /// Waktu kunjungan terakhir, milidetik epoch.
    time: i64,
    count: u32,
}

#[derive(Serialize, Deserialize, Default)]
struct HistoryFile {
    next_id: u64,
    /// Terlama di depan, terbaru di belakang.
    visits: Vec<Visit>,
}

#[derive(Serialize, Deserialize)]
#[serde(default)]
struct Shield {
    enabled: bool,
    /// Situs yang dikecualikan dari pemblokiran.
    allowed_sites: BTreeSet<String>,
    blocked_total: u64,
}

impl Default for Shield {
    fn default() -> Self {
        Shield { enabled: true, allowed_sites: BTreeSet::new(), blocked_total: 0 }
    }
}

#[derive(Serialize)]
struct Suggestion<'a> {
    kind: &'static str,
    url: &'a str,
    title: &'a str,
}

#[derive(Default)]
struct Store {
    dir: PathBuf,
    rules: HashSet<String>,
    marks: BookmarkFile,
    history: HistoryFile,
    shield: Shield,
    blocked_hits: u64,
    requests_seen: u64,
    history_dirty: bool,
    shield_dirty: bool,
}

fn read_json<T: Default + for<'de> Deserialize<'de>>(path: &Path) -> T {
    fs::read_to_string(path)
        .ok()
        .and_then(|text| serde_json::from_str(&text).ok())
        .unwrap_or_default()
}

/// Tulis ke berkas sementara lalu ganti nama, supaya data tidak rusak bila
/// aplikasi dimatikan di tengah penulisan.
fn write_json<T: Serialize>(path: &Path, value: &T) {
    if let Ok(text) = serde_json::to_string(value) {
        if let Some(dir) = path.parent() {
            let _ = fs::create_dir_all(dir);
        }
        let tmp = path.with_extension("tmp");
        if fs::write(&tmp, text).is_ok() {
            let _ = fs::rename(&tmp, path);
        }
    }
}

fn parse_rule(line: &str) -> Option<String> {
    let line = line.trim();
    if line.is_empty() || line.starts_with('!') || line.starts_with('#') {
        return None;
    }
    let rule = line.strip_prefix("||").unwrap_or(line);
    let rule = rule.split(['^', '/', '*', '|']).next().unwrap_or(rule);
    if rule.is_empty() {
        return None;
    }
    Some(rule.to_ascii_lowercase())
}

fn host_of_url(url: &str) -> Option<String> {
    let rest = url.split_once("://")?.1;
    let authority = rest.split(['/', '?', '#']).next()?;
    let authority = authority.rsplit('@').next()?;
    let host = authority.split(':').next()?;
    if host.is_empty() {
        None
    } else {
        Some(host.to_ascii_lowercase())
    }
}

fn site_of(host: &str) -> &str {
    host.strip_prefix("www.").unwrap_or(host)
}

/// Cocok bila host itu sendiri atau salah satu domain induknya ada di aturan.
fn is_blocked(host: &str, rules: &HashSet<String>) -> bool {
    let mut rest = host;
    loop {
        if rules.contains(rest) {
            return true;
        }
        match rest.split_once('.') {
            Some((_, parent)) => rest = parent,
            None => return false,
        }
    }
}

/// Nilai kecocokan saran; `None` bila tidak semua kata ditemukan.
fn match_score(words: &[String], url: &str, title: &str) -> Option<i64> {
    let address = url.split_once("://").map_or(url, |(_, rest)| rest).to_lowercase();
    let address = address.strip_prefix("www.").unwrap_or(&address);
    let title = title.to_lowercase();
    let mut score = 0;
    for word in words {
        if address.starts_with(word.as_str()) {
            score += 60;
        } else if title.split_whitespace().any(|part| part.starts_with(word.as_str())) {
            score += 40;
        } else if address.split('/').next().is_some_and(|host| host.contains(word.as_str())) {
            score += 25;
        } else if address.contains(word.as_str()) || title.contains(word.as_str()) {
            score += 10;
        } else {
            return None;
        }
    }
    Some(score)
}

fn words_of(query: &str) -> Vec<String> {
    query.to_lowercase().split_whitespace().map(str::to_string).collect()
}

impl Store {
    fn open(dir: PathBuf) -> Self {
        let mut rules: HashSet<String> =
            DEFAULT_BLOCKLIST.iter().map(|host| host.to_string()).collect();
        if let Ok(text) = fs::read_to_string(dir.join("blocklist.txt")) {
            rules.extend(text.lines().filter_map(parse_rule));
        }
        Store {
            marks: read_json(&dir.join("bookmarks.json")),
            history: read_json(&dir.join("history.json")),
            shield: read_json(&dir.join("shield.json")),
            rules,
            dir,
            ..Store::default()
        }
    }

    fn save_marks(&self) {
        write_json(&self.dir.join("bookmarks.json"), &self.marks);
    }

    fn save_shield(&mut self) {
        write_json(&self.dir.join("shield.json"), &self.shield);
        self.shield_dirty = false;
    }

    fn flush(&mut self) {
        if self.history_dirty {
            write_json(&self.dir.join("history.json"), &self.history);
            self.history_dirty = false;
        }
        if self.shield_dirty {
            self.save_shield();
        }
    }

    fn add_bookmark(&mut self, url: &str, title: &str) -> Option<Bookmark> {
        let url = url.trim();
        if url.is_empty() {
            return None;
        }
        if let Some(existing) = self.marks.bookmarks.iter().find(|mark| mark.url == url) {
            return Some(existing.clone());
        }
        let title = if title.trim().is_empty() { url } else { title.trim() };
        let mark = Bookmark {
            id: self.marks.next_id,
            url: url.to_string(),
            title: title.to_string(),
        };
        self.marks.next_id += 1;
        self.marks.bookmarks.push(mark.clone());
        self.save_marks();
        Some(mark)
    }

    /// Kembalikan bookmark yang baru dihapus ke urutan semula.
    fn restore_bookmark(&mut self, id: u64, url: &str, title: &str) {
        if self.marks.bookmarks.iter().any(|mark| mark.id == id || mark.url == url) {
            return;
        }
        let at = self.marks.bookmarks.partition_point(|mark| mark.id < id);
        self.marks.bookmarks.insert(
            at,
            Bookmark { id, url: url.to_string(), title: title.to_string() },
        );
        self.marks.next_id = self.marks.next_id.max(id + 1);
        self.save_marks();
    }

    fn rename_bookmark(&mut self, id: u64, title: &str) {
        let title = title.trim();
        if title.is_empty() {
            return;
        }
        if let Some(mark) = self.marks.bookmarks.iter_mut().find(|mark| mark.id == id) {
            mark.title = title.to_string();
            self.save_marks();
        }
    }

    fn remove_bookmark(&mut self, id: u64) {
        self.marks.bookmarks.retain(|mark| mark.id != id);
        self.save_marks();
    }

    fn bookmark_id(&self, url: &str) -> i64 {
        self.marks
            .bookmarks
            .iter()
            .find(|mark| mark.url == url)
            .map_or(-1, |mark| mark.id as i64)
    }

    fn add_visit(&mut self, url: &str, title: &str, time: i64) {
        if !(url.starts_with("http://") || url.starts_with("https://")) {
            return;
        }
        let visits = &mut self.history.visits;
        let mut visit = match visits.iter().rposition(|visit| visit.url == url) {
            Some(at) => visits.remove(at),
            None => {
                let id = self.history.next_id;
                self.history.next_id += 1;
                Visit { id, url: url.to_string(), title: String::new(), time, count: 0 }
            }
        };
        visit.time = time;
        visit.count += 1;
        if !title.trim().is_empty() {
            visit.title = title.trim().to_string();
        }
        visits.push(visit);
        if visits.len() > MAX_HISTORY {
            let extra = visits.len() - MAX_HISTORY;
            visits.drain(..extra);
        }
        self.history_dirty = true;
    }

    /// Judul sering baru datang setelah halaman tercatat.
    fn title_visit(&mut self, url: &str, title: &str) {
        let title = title.trim();
        if title.is_empty() {
            return;
        }
        if let Some(visit) = self.history.visits.iter_mut().rev().find(|visit| visit.url == url) {
            if visit.title != title {
                visit.title = title.to_string();
                self.history_dirty = true;
            }
        }
    }

    fn list_history(&self, query: &str, limit: usize) -> Vec<&Visit> {
        let words = words_of(query);
        self.history
            .visits
            .iter()
            .rev()
            .filter(|visit| match_score(&words, &visit.url, &visit.title).is_some())
            .take(limit)
            .collect()
    }

    fn remove_visit(&mut self, id: u64) {
        self.history.visits.retain(|visit| visit.id != id);
        self.history_dirty = true;
    }

    fn clear_history(&mut self) {
        self.history.visits.clear();
        self.history_dirty = true;
        self.flush();
    }

    fn suggest(&self, query: &str, limit: usize) -> Vec<Suggestion<'_>> {
        let words = words_of(query);
        if words.is_empty() {
            return Vec::new();
        }
        let mut found: Vec<(i64, Suggestion)> = Vec::new();
        for mark in &self.marks.bookmarks {
            if let Some(score) = match_score(&words, &mark.url, &mark.title) {
                found.push((
                    score + 30,
                    Suggestion { kind: "bookmark", url: &mark.url, title: &mark.title },
                ));
            }
        }
        let newest = self.history.visits.len() as i64;
        for (at, visit) in self.history.visits.iter().enumerate() {
            if let Some(score) = match_score(&words, &visit.url, &visit.title) {
                let often = (visit.count.min(10) * 3) as i64;
                let fresh = 20 - (newest - at as i64).min(20);
                found.push((
                    score + often + fresh,
                    Suggestion { kind: "history", url: &visit.url, title: &visit.title },
                ));
            }
        }
        found.sort_by(|a, b| b.0.cmp(&a.0));
        let mut seen = HashSet::new();
        found
            .into_iter()
            .map(|(_, item)| item)
            .filter(|item| seen.insert(item.url.trim_end_matches('/')))
            .take(limit)
            .collect()
    }

    fn should_block(&mut self, url: &str, page: &str) -> bool {
        let Some(host) = host_of_url(url) else { return false };
        self.requests_seen += 1;
        if !self.shield.enabled || !is_blocked(&host, &self.rules) {
            return false;
        }
        if let Some(page_host) = host_of_url(page) {
            if self.shield.allowed_sites.contains(site_of(&page_host)) {
                return false;
            }
        }
        self.blocked_hits += 1;
        self.shield.blocked_total += 1;
        self.shield_dirty = true;
        true
    }

    fn allow_site(&mut self, host: &str, allowed: bool) {
        let host = host.to_ascii_lowercase();
        let site = site_of(&host).to_string();
        if site.is_empty() {
            return;
        }
        if allowed {
            self.shield.allowed_sites.insert(site);
        } else {
            self.shield.allowed_sites.remove(&site);
        }
        self.save_shield();
    }

    fn stats(&self) -> String {
        serde_json::json!({
            "blocked_hits": self.blocked_hits,
            "blocked_total": self.shield.blocked_total,
            "requests_seen": self.requests_seen,
            "bookmarks": self.marks.bookmarks.len(),
            "history": self.history.visits.len(),
            "rules": self.rules.len(),
            "enabled": self.shield.enabled,
            "allowed_sites": self.shield.allowed_sites,
            "initialized": true,
        })
        .to_string()
    }
}

static STORE: Mutex<Option<Store>> = Mutex::new(None);

fn lock_store() -> MutexGuard<'static, Option<Store>> {
    STORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// Jalankan `work` pada store; `fallback` bila `init` belum dipanggil.
fn with_store<T>(fallback: T, work: impl FnOnce(&mut Store) -> T) -> T {
    match lock_store().as_mut() {
        Some(store) => work(store),
        None => fallback,
    }
}

fn text(env: &mut JNIEnv, value: &JString) -> String {
    env.get_string(value).map(Into::into).unwrap_or_default()
}

fn new_string(env: &mut JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn json<T: Serialize>(value: &T, fallback: &str) -> String {
    serde_json::to_string(value).unwrap_or_else(|_| fallback.to_string())
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_init<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    files_dir: JString<'local>,
) -> jboolean {
    let dir = text(&mut env, &files_dir);
    if dir.is_empty() {
        return 0;
    }
    let mut guard = lock_store();
    // Activity dapat dibuat ulang (mis. ganti tema) dalam proses yang sama.
    if guard.is_none() {
        *guard = Some(Store::open(PathBuf::from(dir)));
    }
    1
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_flush<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    with_store((), Store::flush);
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_addBookmark<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
    title: JString<'local>,
) -> jlong {
    let url = text(&mut env, &url);
    let title = text(&mut env, &title);
    with_store(-1, |store| store.add_bookmark(&url, &title).map_or(-1, |mark| mark.id as jlong))
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_restoreBookmark<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    id: jlong,
    url: JString<'local>,
    title: JString<'local>,
) {
    let url = text(&mut env, &url);
    let title = text(&mut env, &title);
    with_store((), |store| store.restore_bookmark(id as u64, &url, &title));
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_renameBookmark<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    id: jlong,
    title: JString<'local>,
) {
    let title = text(&mut env, &title);
    with_store((), |store| store.rename_bookmark(id as u64, &title));
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_removeBookmark<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    id: jlong,
) {
    with_store((), |store| store.remove_bookmark(id as u64));
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_bookmarkId<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jlong {
    let url = text(&mut env, &url);
    with_store(-1, |store| store.bookmark_id(&url))
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_listBookmarks<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let out = with_store("[]".to_string(), |store| json(&store.marks.bookmarks, "[]"));
    new_string(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_addVisit<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
    title: JString<'local>,
    time: jlong,
) {
    let url = text(&mut env, &url);
    let title = text(&mut env, &title);
    with_store((), |store| store.add_visit(&url, &title, time));
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_titleVisit<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
    title: JString<'local>,
) {
    let url = text(&mut env, &url);
    let title = text(&mut env, &title);
    with_store((), |store| store.title_visit(&url, &title));
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_listHistory<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    query: JString<'local>,
    limit: jint,
) -> jstring {
    let query = text(&mut env, &query);
    let out = with_store("[]".to_string(), |store| {
        json(&store.list_history(&query, limit.max(0) as usize), "[]")
    });
    new_string(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_removeVisit<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    id: jlong,
) {
    with_store((), |store| store.remove_visit(id as u64));
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_clearHistory<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    with_store((), Store::clear_history);
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_suggest<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    query: JString<'local>,
    limit: jint,
) -> jstring {
    let query = text(&mut env, &query);
    let out = with_store("[]".to_string(), |store| {
        json(&store.suggest(&query, limit.max(0) as usize), "[]")
    });
    new_string(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_shouldBlock<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
    page: JString<'local>,
) -> jboolean {
    let url = text(&mut env, &url);
    let page = text(&mut env, &page);
    with_store(0, |store| store.should_block(&url, &page) as jboolean)
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_setShield<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    enabled: jboolean,
) {
    with_store((), |store| {
        store.shield.enabled = enabled != 0;
        store.save_shield();
    });
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_allowSite<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    host: JString<'local>,
    allowed: jboolean,
) {
    let host = text(&mut env, &host);
    with_store((), |store| store.allow_site(&host, allowed != 0));
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_stats<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let out = with_store(r#"{"initialized":false}"#.to_string(), |store| store.stats());
    new_string(&mut env, &out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn store(name: &str) -> Store {
        let dir = std::env::temp_dir().join(format!("ember-{}-{name}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        Store::open(dir)
    }

    #[test]
    fn parses_rules() {
        assert_eq!(parse_rule("||ads.example.com^"), Some("ads.example.com".to_string()));
        assert_eq!(parse_rule("  ! komentar"), None);
        assert_eq!(parse_rule("tracker.io/path"), Some("tracker.io".to_string()));
    }

    #[test]
    fn extracts_hosts() {
        assert_eq!(
            host_of_url("https://ads.doubleclick.net/path?x=1"),
            Some("ads.doubleclick.net".to_string())
        );
        assert_eq!(
            host_of_url("http://user:pass@Example.com:8080/"),
            Some("example.com".to_string())
        );
        assert_eq!(host_of_url("about:blank"), None);
    }

    #[test]
    fn blocks_subdomains_only() {
        let rules = HashSet::from(["doubleclick.net".to_string()]);
        assert!(is_blocked("ads.doubleclick.net", &rules));
        assert!(is_blocked("doubleclick.net", &rules));
        assert!(!is_blocked("notdoubleclick.net", &rules));
        assert!(!is_blocked("net", &rules));
    }

    #[test]
    fn shield_respects_switch_and_exceptions() {
        let mut store = store("shield");
        let ad = "https://ads.doubleclick.net/x";
        assert!(store.should_block(ad, "https://news.id/a"));
        store.allow_site("www.news.id", true);
        assert!(!store.should_block(ad, "https://news.id/a"));
        assert!(!store.should_block(ad, "https://www.news.id/a"));
        assert!(store.should_block(ad, "https://other.id/"));
        store.shield.enabled = false;
        assert!(!store.should_block(ad, "https://other.id/"));
        assert_eq!(store.shield.blocked_total, 2);
    }

    #[test]
    fn bookmarks_are_unique_and_restorable() {
        let mut store = store("marks");
        let first = store.add_bookmark("https://a.id/", "A").unwrap();
        store.add_bookmark("https://b.id/", "").unwrap();
        assert_eq!(store.add_bookmark("https://a.id/", "lagi").unwrap().id, first.id);
        assert_eq!(store.marks.bookmarks[1].title, "https://b.id/");
        store.remove_bookmark(first.id);
        assert_eq!(store.bookmark_id("https://a.id/"), -1);
        store.restore_bookmark(first.id, "https://a.id/", "A");
        assert_eq!(store.marks.bookmarks[0].url, "https://a.id/");
        store.rename_bookmark(first.id, " Alfa ");

        let again = Store::open(store.dir.clone());
        assert_eq!(again.marks.bookmarks.len(), 2);
        assert_eq!(again.marks.bookmarks[0].title, "Alfa");
    }

    #[test]
    fn history_merges_repeat_visits() {
        let mut store = store("history");
        store.add_visit("https://a.id/", "", 1);
        store.add_visit("https://b.id/", "B", 2);
        store.add_visit("https://a.id/", "", 3);
        store.title_visit("https://a.id/", "Alfa");
        store.add_visit("about:blank", "", 4);
        let list = store.list_history("", 10);
        assert_eq!(list.len(), 2);
        assert_eq!((list[0].title.as_str(), list[0].count, list[0].time), ("Alfa", 2, 3));
        assert_eq!(store.list_history("alf", 10).len(), 1);
        store.flush();
        assert_eq!(Store::open(store.dir.clone()).history.visits.len(), 2);
    }

    #[test]
    fn suggestions_rank_and_dedupe() {
        let mut store = store("suggest");
        store.add_visit("https://news.id/kopi-git", "Kopi", 1);
        store.add_visit("https://github.com/", "GitHub", 2);
        store.add_bookmark("https://github.com", "GitHub").unwrap();
        let list = store.suggest("git", 5);
        assert_eq!(list.len(), 2);
        assert_eq!((list[0].kind, list[0].url), ("bookmark", "https://github.com"));
        assert!(store.suggest("kopi news", 5).len() == 1);
        assert!(store.suggest("  ", 5).is_empty());
    }
}
