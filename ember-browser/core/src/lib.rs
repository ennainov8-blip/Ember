//! Core Ember: bookmark, riwayat, unduhan, deteksi media, saran alamat, dan pemblokir iklan.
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
const MAX_DOWNLOADS: usize = 500;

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

#[derive(Serialize, Deserialize, Clone, Default)]
#[serde(default)]
struct DownloadRecord {
    id: u64,
    /// Pengenal mesin: GID aria2, "dm:<id>", "hls:<id>", atau "dash:<id>".
    gid: String,
    /// "aria2", "hls", "dash", atau "dm".
    engine: String,
    url: String,
    filename: String,
    path: String,
    content_uri: String,
    mime: String,
    /// "video", "audio", "stream", "torrent", atau "file".
    kind: String,
    referer: String,
    user_agent: String,
    stream_id: String,
    /// "queued", "active", "paused", "complete", atau "error".
    status: String,
    total: i64,
    done: i64,
    speed: i64,
    connections: u32,
    error: String,
    created_at: i64,
    updated_at: i64,
}

#[derive(Serialize, Deserialize, Default)]
struct DownloadFile {
    next_id: u64,
    /// Terlama di depan, terbaru di belakang.
    items: Vec<DownloadRecord>,
}

#[derive(Serialize, Clone, Debug, PartialEq, Eq)]
struct MediaMatch {
    kind: &'static str,
    mime: &'static str,
    ext: &'static str,
    is_stream: bool,
    is_segment: bool,
    filename: String,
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
    downloads: DownloadFile,
    shield: Shield,
    blocked_hits: u64,
    requests_seen: u64,
    history_dirty: bool,
    shield_dirty: bool,
    downloads_dirty: bool,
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

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(if bytes[i] == b'+' { b' ' } else { bytes[i] });
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn sanitize_filename(name: &str, fallback_ext: &str) -> String {
    let decoded = percent_decode(name);
    let base = decoded.rsplit(['/', '\\']).next().unwrap_or(&decoded);
    let mut clean = String::with_capacity(base.len());
    for ch in base.chars() {
        let bad = ch.is_control()
            || matches!(ch, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*');
        if bad {
            clean.push('_');
        } else {
            clean.push(ch);
        }
    }
    let clean = clean.trim().trim_matches('.').to_string();
    let mut clean = if clean.is_empty() {
        if fallback_ext.is_empty() {
            "ember-download".to_string()
        } else {
            format!("ember-media.{fallback_ext}")
        }
    } else {
        clean
    };
    if !fallback_ext.is_empty() && !clean.to_ascii_lowercase().ends_with(&format!(".{fallback_ext}")) {
        if let Some((stem, existing_ext)) = clean.rsplit_once('.') {
            if existing_ext.len() > 5 || existing_ext.is_empty() || stem.is_empty() {
                clean.push('.');
                clean.push_str(fallback_ext);
            }
        } else {
            clean.push('.');
            clean.push_str(fallback_ext);
        }
    }
    // Batasi panjang agar aman di FAT32/Android (255 byte) termasuk sufiks renama otomatis.
    if clean.chars().count() > 120 {
        let (stem, ext) = match clean.rsplit_once('.') {
            Some((s, e)) if e.len() <= 8 => (s, format!(".{e}")),
            _ => (clean.as_str(), String::new()),
        };
        let keep = 120usize.saturating_sub(ext.chars().count());
        let mut short: String = stem.chars().take(keep).collect();
        short.push_str(&ext);
        clean = short;
    }
    clean
}

fn query_value<'a>(query: &'a str, key: &str) -> Option<&'a str> {
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k.eq_ignore_ascii_case(key) && !v.is_empty() {
                return Some(v);
            }
        }
    }
    None
}

fn path_ext(path: &str) -> Option<String> {
    let file = path.rsplit('/').next()?;
    let (_, ext) = file.rsplit_once('.')?;
    let ext = ext.to_ascii_lowercase();
    if ext.is_empty() || ext.len() > 8 {
        None
    } else {
        Some(ext)
    }
}

fn media_info_for_ext(ext: &str) -> Option<(&'static str, &'static str, bool, bool)> {
    // (kind, mime, is_stream, is_segment)
    match ext {
        "mp4" | "m4v" => Some(("video", "video/mp4", false, false)),
        "webm" => Some(("video", "video/webm", false, false)),
        "mkv" => Some(("video", "video/x-matroska", false, false)),
        "mov" => Some(("video", "video/quicktime", false, false)),
        "avi" => Some(("video", "video/x-msvideo", false, false)),
        "flv" => Some(("video", "video/x-flv", false, false)),
        "3gp" => Some(("video", "video/3gpp", false, false)),
        "ogv" => Some(("video", "video/ogg", false, false)),
        "mp3" => Some(("audio", "audio/mpeg", false, false)),
        "m4a" => Some(("audio", "audio/mp4", false, false)),
        "aac" => Some(("audio", "audio/aac", false, false)),
        "ogg" => Some(("audio", "audio/ogg", false, false)),
        "opus" => Some(("audio", "audio/opus", false, false)),
        "flac" => Some(("audio", "audio/flac", false, false)),
        "wav" => Some(("audio", "audio/wav", false, false)),
        "weba" => Some(("audio", "audio/webm", false, false)),
        "m3u8" => Some(("stream", "application/vnd.apple.mpegurl", true, false)),
        "mpd" => Some(("stream", "application/dash+xml", true, false)),
        "ts" | "m4s" | "m4f" | "cmfv" | "cmfa" => Some(("video", "video/mp2t", false, true)),
        _ => None,
    }
}

fn media_info_for_mime(mime: &str) -> Option<(&'static str, &'static str, &'static str, bool)> {
    let lower = percent_decode(mime).to_ascii_lowercase();
    let base = lower.split(';').next().unwrap_or(&lower).trim();
    match base {
        "video/mp4" | "video/m4v" => Some(("video", "video/mp4", "mp4", false)),
        "video/webm" => Some(("video", "video/webm", "webm", false)),
        "video/x-matroska" => Some(("video", "video/x-matroska", "mkv", false)),
        "video/quicktime" => Some(("video", "video/quicktime", "mov", false)),
        "video/x-flv" => Some(("video", "video/x-flv", "flv", false)),
        "video/3gpp" => Some(("video", "video/3gpp", "3gp", false)),
        "video/ogg" => Some(("video", "video/ogg", "ogv", false)),
        "audio/mpeg" | "audio/mp3" => Some(("audio", "audio/mpeg", "mp3", false)),
        "audio/mp4" | "audio/x-m4a" | "audio/m4a" => Some(("audio", "audio/mp4", "m4a", false)),
        "audio/aac" => Some(("audio", "audio/aac", "aac", false)),
        "audio/ogg" => Some(("audio", "audio/ogg", "ogg", false)),
        "audio/opus" => Some(("audio", "audio/opus", "opus", false)),
        "audio/flac" => Some(("audio", "audio/flac", "flac", false)),
        "audio/wav" | "audio/x-wav" => Some(("audio", "audio/wav", "wav", false)),
        "audio/webm" => Some(("audio", "audio/webm", "weba", false)),
        "application/vnd.apple.mpegurl" | "application/x-mpegurl" => {
            Some(("stream", "application/vnd.apple.mpegurl", "m3u8", true))
        }
        "application/dash+xml" => Some(("stream", "application/dash+xml", "mpd", true)),
        _ => None,
    }
}

fn is_noise_media_url(url_lower: &str) -> bool {
    const NOISE: &[&str] = &[
        "1x1",
        "pixel",
        "beacon",
        "spacer",
        "blank.",
        "sprite",
        "favicon",
        "analytics",
        "/ping",
        "/collect",
        "/log?",
        "/ads/",
        "/adserver",
    ];
    NOISE.iter().any(|needle| url_lower.contains(needle))
}

fn classify_media(url: &str) -> Option<MediaMatch> {
    let trimmed = url.trim();
    let lower = trimmed.to_ascii_lowercase();
    if !(lower.starts_with("http://") || lower.starts_with("https://")) {
        return None;
    }
    if is_noise_media_url(&lower) {
        return None;
    }
    let without_frag = trimmed.split('#').next().unwrap_or(trimmed);
    let (base, query) = without_frag.split_once('?').unwrap_or((without_frag, ""));
    let path_part = base
        .split_once("://")
        .map_or("", |(_, rest)| rest.split_once('/').map_or("", |(_, p)| p));
    let decoded_path = percent_decode(path_part);

    // 1. Cek ekstensi langsung di path.
    if let Some(ext) = path_ext(&decoded_path) {
        if let Some((kind, mime, is_stream, is_segment)) = media_info_for_ext(&ext) {
            // Hindari potongan segmen HLS/DASH yang membanjiri daftar media.
            let seg_noise = is_segment
                || (ext == "ts"
                    && (lower.contains("seg") || lower.contains("chunk") || lower.contains("frag")));
            if seg_noise {
                return Some(MediaMatch {
                    kind,
                    mime,
                    ext: match ext.as_str() {
                        "ts" => "ts",
                        "m4s" => "m4s",
                        "m4f" => "m4f",
                        "cmfv" => "cmfv",
                        _ => "cmfa",
                    },
                    is_stream: false,
                    is_segment: true,
                    filename: sanitize_filename(
                        decoded_path.rsplit('/').next().unwrap_or("segment"),
                        &ext,
                    ),
                });
            }
            let static_ext = match ext.as_str() {
                "mp4" => "mp4",
                "m4v" => "m4v",
                "webm" => "webm",
                "mkv" => "mkv",
                "mov" => "mov",
                "avi" => "avi",
                "flv" => "flv",
                "3gp" => "3gp",
                "ogv" => "ogv",
                "mp3" => "mp3",
                "m4a" => "m4a",
                "aac" => "aac",
                "ogg" => "ogg",
                "opus" => "opus",
                "flac" => "flac",
                "wav" => "wav",
                "weba" => "weba",
                "m3u8" => "m3u8",
                "mpd" => "mpd",
                _ => "bin",
            };
            let raw_name = decoded_path.rsplit('/').next().unwrap_or("media");
            return Some(MediaMatch {
                kind,
                mime,
                ext: static_ext,
                is_stream,
                is_segment: false,
                filename: sanitize_filename(raw_name, static_ext),
            });
        }
    }

    // 2. Cek petunjuk Smooth Streaming (/manifest).
    if decoded_path.to_ascii_lowercase().contains(".ism/manifest") {
        return Some(MediaMatch {
            kind: "stream",
            mime: "application/vnd.ms-sstr+xml",
            ext: "ism",
            is_stream: true,
            is_segment: false,
            filename: sanitize_filename("stream.ism", "ism"),
        });
    }

    // 3. Cek petunjuk MIME/format di query parameter (umum pada CDN video/audio).
    for key in ["mime", "content-type", "content_type", "type"] {
        if let Some(val) = query_value(query, key) {
            if let Some((kind, mime, ext, is_stream)) = media_info_for_mime(val) {
                let raw_name = query_value(query, "title")
                    .or_else(|| query_value(query, "filename"))
                    .or_else(|| query_value(query, "name"))
                    .or_else(|| decoded_path.rsplit('/').next().filter(|s| !s.is_empty()))
                    .unwrap_or("ember-media");
                return Some(MediaMatch {
                    kind,
                    mime,
                    ext,
                    is_stream,
                    is_segment: false,
                    filename: sanitize_filename(raw_name, ext),
                });
            }
        }
    }

    // 4. Cek parameter file/format bernilai ekstensi media.
    for key in ["format", "ext"] {
        if let Some(val) = query_value(query, key) {
            let ext = val.trim_start_matches('.').to_ascii_lowercase();
            if let Some((kind, mime, is_stream, false)) = media_info_for_ext(&ext) {
                let static_ext = match ext.as_str() {
                    "mp4" => "mp4",
                    "webm" => "webm",
                    "mkv" => "mkv",
                    "mp3" => "mp3",
                    "m4a" => "m4a",
                    "aac" => "aac",
                    "m3u8" => "m3u8",
                    "mpd" => "mpd",
                    _ => continue,
                };
                let raw_name = decoded_path
                    .rsplit('/')
                    .next()
                    .filter(|s| !s.is_empty())
                    .unwrap_or("ember-media");
                return Some(MediaMatch {
                    kind,
                    mime,
                    ext: static_ext,
                    is_stream,
                    is_segment: false,
                    filename: sanitize_filename(raw_name, static_ext),
                });
            }
        }
    }

    None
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
            downloads: read_json(&dir.join("downloads.json")),
            shield: read_json(&dir.join("shield.json")),
            rules,
            dir,
            ..Store::default()
        }
    }

    fn save_marks(&self) {
        write_json(&self.dir.join("bookmarks.json"), &self.marks);
    }

    fn save_downloads(&mut self) {
        write_json(&self.dir.join("downloads.json"), &self.downloads);
        self.downloads_dirty = false;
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
        if self.downloads_dirty {
            self.save_downloads();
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

    fn upsert_download(&mut self, mut record: DownloadRecord) -> u64 {
        let now = record.updated_at;
        let existing = if record.id > 0 {
            self.downloads.items.iter().position(|item| item.id == record.id)
        } else if !record.gid.is_empty() {
            self.downloads.items.iter().position(|item| item.gid == record.gid)
        } else {
            None
        };
        let id = match existing {
            Some(at) => {
                let prev = &self.downloads.items[at];
                record.id = prev.id;
                if record.created_at == 0 {
                    record.created_at = prev.created_at;
                }
                if record.filename.is_empty() {
                    record.filename = prev.filename.clone();
                }
                if record.url.is_empty() {
                    record.url = prev.url.clone();
                }
                if record.referer.is_empty() {
                    record.referer = prev.referer.clone();
                }
                if record.user_agent.is_empty() {
                    record.user_agent = prev.user_agent.clone();
                }
                if record.content_uri.is_empty() {
                    record.content_uri = prev.content_uri.clone();
                }
                if record.path.is_empty() {
                    record.path = prev.path.clone();
                }
                if record.mime.is_empty() {
                    record.mime = prev.mime.clone();
                }
                if record.kind.is_empty() {
                    record.kind = prev.kind.clone();
                }
                record.updated_at = now;
                let id = record.id;
                self.downloads.items[at] = record;
                id
            }
            None => {
                let id = self.downloads.next_id.max(1);
                self.downloads.next_id = id + 1;
                record.id = id;
                if record.created_at == 0 {
                    record.created_at = now;
                }
                record.updated_at = now;
                self.downloads.items.push(record);
                if self.downloads.items.len() > MAX_DOWNLOADS {
                    let extra = self.downloads.items.len() - MAX_DOWNLOADS;
                    self.downloads.items.drain(..extra);
                }
                id
            }
        };
        self.save_downloads();
        id
    }

    fn list_downloads(&self) -> Vec<&DownloadRecord> {
        self.downloads.items.iter().rev().collect()
    }

    fn remove_download(&mut self, id: u64) -> Option<DownloadRecord> {
        let pos = self.downloads.items.iter().position(|item| item.id == id)?;
        let removed = self.downloads.items.remove(pos);
        self.save_downloads();
        Some(removed)
    }

    fn clear_finished_downloads(&mut self) {
        self.downloads
            .items
            .retain(|item| matches!(item.status.as_str(), "queued" | "active" | "paused"));
        self.save_downloads();
    }

    fn stats(&self) -> String {
        serde_json::json!({
            "blocked_hits": self.blocked_hits,
            "blocked_total": self.shield.blocked_total,
            "requests_seen": self.requests_seen,
            "bookmarks": self.marks.bookmarks.len(),
            "history": self.history.visits.len(),
            "downloads": self.downloads.items.len(),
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

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_classifyMedia<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jstring {
    let url = text(&mut env, &url);
    let out = classify_media(&url)
        .map(|item| json(&item, ""))
        .unwrap_or_default();
    new_string(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_sanitizeFilename<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    name: JString<'local>,
    fallback_ext: JString<'local>,
) -> jstring {
    let name = text(&mut env, &name);
    let fallback_ext = text(&mut env, &fallback_ext);
    let out = sanitize_filename(&name, &fallback_ext);
    new_string(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_upsertDownload<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    record_json: JString<'local>,
) -> jlong {
    let raw = text(&mut env, &record_json);
    let Ok(record) = serde_json::from_str::<DownloadRecord>(&raw) else {
        return -1;
    };
    with_store(-1, |store| store.upsert_download(record) as jlong)
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_listDownloads<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let out = with_store("[]".to_string(), |store| json(&store.list_downloads(), "[]"));
    new_string(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_removeDownload<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    id: jlong,
) {
    if id > 0 {
        with_store((), |store| {
            let _ = store.remove_download(id as u64);
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_ember_Core_clearFinishedDownloads<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    with_store((), Store::clear_finished_downloads);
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

    #[test]
    fn classifies_media_urls() {
        let mp4 = classify_media("https://cdn.example.com/v/Hello%20World.mp4?token=abc").unwrap();
        assert_eq!((mp4.kind, mp4.ext, mp4.is_stream, mp4.is_segment), ("video", "mp4", false, false));
        assert_eq!(mp4.filename, "Hello World.mp4");

        let hls = classify_media("https://stream.example.com/live/master.m3u8?hd=1").unwrap();
        assert_eq!((hls.kind, hls.ext, hls.is_stream), ("stream", "m3u8", true));

        let audio = classify_media("https://cdn.example.com/track/song.m4a").unwrap();
        assert_eq!((audio.kind, audio.ext), ("audio", "m4a"));

        let query = classify_media("https://cdn.example.com/videoplayback?mime=video%2Fmp4&title=Demo").unwrap();
        assert_eq!((query.kind, query.ext, query.filename.as_str()), ("video", "mp4", "Demo.mp4"));

        let seg = classify_media("https://cdn.example.com/hls/seg_001.ts").unwrap();
        assert!(seg.is_segment);

        assert!(classify_media("https://example.com/index.html").is_none());
        assert!(classify_media("https://example.com/ads/promo.mp4").is_none());
        assert!(classify_media("blob:https://example.com/1234").is_none());
    }

    #[test]
    fn sanitizes_filenames_safely() {
        assert_eq!(sanitize_filename("../../evil:file?.mp4", "mp4"), "evil_file_.mp4");
        assert_eq!(sanitize_filename("tanpa_ekstensi", "mp4"), "tanpa_ekstensi.mp4");
        assert_eq!(sanitize_filename("...", "mp3"), "ember-media.mp3");
    }

    #[test]
    fn persists_and_clears_downloads() {
        let mut store = store("downloads");
        let id1 = store.upsert_download(DownloadRecord {
            gid: "abc123".to_string(),
            engine: "aria2".to_string(),
            url: "https://example.com/a.mp4".to_string(),
            filename: "a.mp4".to_string(),
            status: "active".to_string(),
            created_at: 10,
            updated_at: 10,
            ..DownloadRecord::default()
        });
        let id2 = store.upsert_download(DownloadRecord {
            gid: "def456".to_string(),
            engine: "aria2".to_string(),
            url: "https://example.com/b.mp3".to_string(),
            filename: "b.mp3".to_string(),
            status: "complete".to_string(),
            created_at: 20,
            updated_at: 20,
            ..DownloadRecord::default()
        });
        assert_eq!(store.list_downloads().len(), 2);
        // Update via gid preserves id and metadata.
        let id1_again = store.upsert_download(DownloadRecord {
            gid: "abc123".to_string(),
            status: "paused".to_string(),
            updated_at: 30,
            ..DownloadRecord::default()
        });
        assert_eq!(id1_again, id1);
        assert_eq!(store.list_downloads()[1].filename, "a.mp4");
        assert_eq!(store.list_downloads()[1].status, "paused");

        store.clear_finished_downloads();
        let reopened = Store::open(store.dir.clone());
        assert_eq!(reopened.list_downloads().len(), 1);
        assert_eq!(reopened.list_downloads()[0].id, id1);
        let mut reopened = reopened;
        assert!(reopened.remove_download(id2).is_none());
        assert!(reopened.remove_download(id1).is_some());
    }
}
