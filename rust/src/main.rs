mod ws;

use std::env;
use std::fs::{self, File};
use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::thread;

const WEB_UI_HTML: &str = include_str!("webui.html");
const CHUNK_SIZE: usize = 256 * 1024;

struct AppState {
    upload_dir: PathBuf,
    share_dir: PathBuf,
    token: String,
    pin: String,
    clips: Mutex<Vec<String>>,
    ws_clients: Mutex<Vec<TcpStream>>,
    stdout_lock: Mutex<()>,
}

impl AppState {
    fn emit_event(&self, json_line: &str) {
        let _g = self.stdout_lock.lock().unwrap();
        let mut out = io::stdout();
        let _ = writeln!(out, "{}", json_line);
        let _ = out.flush();
    }

    fn broadcast_ws(&self, payload: &str) {
        let mut clients = self.ws_clients.lock().unwrap();
        clients.retain_mut(|stream| ws::write_text_frame(stream, payload).is_ok());
    }

    fn push_clip(&self, text: String, from_android: bool) {
        {
            let mut clips = self.clips.lock().unwrap();
            clips.push(text.clone());
            if clips.len() > 20 {
                let excess = clips.len() - 20;
                clips.drain(0..excess);
            }
        }
        let msg = format!("{{\"type\":\"clip\",\"text\":\"{}\"}}", json_escape(&text));
        self.broadcast_ws(&msg);
        if !from_android {
            let b64 = ws::base64_encode(text.as_bytes());
            self.emit_event(&format!("{{\"event\":\"clipboard\",\"b64\":\"{}\"}}", b64));
        }
    }
}

fn main() {
    let args: Vec<String> = env::args().collect();
    let mut port: u16 = 8080;
    let mut upload_dir = PathBuf::from(".");
    let mut share_dir = PathBuf::from(".");
    let mut token = String::from("dropcore");
    let mut pin = String::from("0000");

    let mut i = 1;
    while i + 1 < args.len() {
        match args[i].as_str() {
            "--port" => {
                if let Ok(p) = args[i + 1].parse::<u16>() {
                    port = p;
                }
            }
            "--upload-dir" => upload_dir = PathBuf::from(&args[i + 1]),
            "--share-dir" => share_dir = PathBuf::from(&args[i + 1]),
            "--token" => token = args[i + 1].clone(),
            "--pin" => pin = args[i + 1].clone(),
            _ => {}
        }
        i += 2;
    }

    let _ = fs::create_dir_all(&upload_dir);
    let _ = fs::create_dir_all(&share_dir);

    let state = Arc::new(AppState {
        upload_dir,
        share_dir,
        token,
        pin,
        clips: Mutex::new(Vec::new()),
        ws_clients: Mutex::new(Vec::new()),
        stdout_lock: Mutex::new(()),
    });

    let listener = match TcpListener::bind(("0.0.0.0", port)) {
        Ok(l) => l,
        Err(e) => {
            state.emit_event(&format!(
                "{{\"event\":\"error\",\"message\":\"{}\"}}",
                json_escape(&e.to_string())
            ));
            std::process::exit(1);
        }
    };

    state.emit_event(&format!("{{\"event\":\"ready\",\"port\":{}}}", port));

    // Stdin control thread from Android service
    let stdin_state = Arc::clone(&state);
    thread::spawn(move || {
        let stdin = io::stdin();
        for line in stdin.lock().lines() {
            match line {
                Ok(cmd) => {
                    if cmd == "QUIT" {
                        std::process::exit(0);
                    } else if let Some(b64) = cmd.strip_prefix("CLIP|") {
                        if let Some(bytes) = ws::base64_decode(b64) {
                            let text = String::from_utf8_lossy(&bytes).into_owned();
                            if !text.is_empty() {
                                stdin_state.push_clip(text, true);
                            }
                        }
                    } else if cmd == "REFRESH_FILES" {
                        stdin_state.broadcast_ws("{\"type\":\"files\"}");
                    }
                }
                Err(_) => break,
            }
        }
        std::process::exit(0);
    });

    for incoming in listener.incoming() {
        if let Ok(stream) = incoming {
            let _ = stream.set_nodelay(true);
            let st = Arc::clone(&state);
            thread::spawn(move || {
                handle_connection(stream, st);
            });
        }
    }
}

fn handle_connection(stream: TcpStream, state: Arc<AppState>) {
    let mut reader = BufReader::with_capacity(64 * 1024, stream);
    let mut req_line = String::new();
    if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
        return;
    }
    let parts: Vec<&str> = req_line.trim().split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }
    let method = parts[0].to_string();
    let target = parts[1].to_string();

    let mut content_length: u64 = 0;
    let mut cookie_header = String::new();
    let mut ws_key = String::new();
    let mut upgrade_ws = false;

    loop {
        let mut line = String::new();
        if reader.read_line(&mut line).unwrap_or(0) == 0 {
            return;
        }
        let trimmed = line.trim_end_matches(&['\r', '\n'][..]);
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            let kl = k.trim().to_ascii_lowercase();
            let vv = v.trim();
            match kl.as_str() {
                "content-length" => content_length = vv.parse::<u64>().unwrap_or(0),
                "cookie" => cookie_header = vv.to_string(),
                "sec-websocket-key" => ws_key = vv.to_string(),
                "upgrade" if vv.eq_ignore_ascii_case("websocket") => upgrade_ws = true,
                _ => {}
            }
        }
    }

    let (path, query) = match target.split_once('?') {
        Some((p, q)) => (p, q),
        None => (target.as_str(), ""),
    };

    // Token login via QR URL: GET /?t=<token>
    if method == "GET" && path == "/" {
        if let Some(t) = query_param(query, "t") {
            if t == state.token {
                let mut stream = reader.into_inner();
                let resp = format!(
                    "HTTP/1.1 302 Found\r\nLocation: /\r\nSet-Cookie: dc_auth={}; Path=/; HttpOnly; SameSite=Lax\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    state.token
                );
                let _ = stream.write_all(resp.as_bytes());
                return;
            }
        }
        let mut stream = reader.into_inner();
        send_response(&mut stream, "200 OK", "text/html; charset=utf-8", WEB_UI_HTML.as_bytes());
        return;
    }

    // PIN authentication
    if method == "POST" && path == "/api/auth" {
        let mut body = vec![0u8; content_length.min(64) as usize];
        let _ = reader.read_exact(&mut body);
        let mut stream = reader.into_inner();
        let entered = String::from_utf8_lossy(&body).trim().to_string();
        if entered == state.pin {
            let resp = format!(
                "HTTP/1.1 200 OK\r\nSet-Cookie: dc_auth={}; Path=/; HttpOnly; SameSite=Lax\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK",
                state.token
            );
            let _ = stream.write_all(resp.as_bytes());
        } else {
            send_response(&mut stream, "401 Unauthorized", "text/plain", b"Invalid PIN");
        }
        return;
    }

    // Auth check for all protected routes
    let authed = is_authorized(&cookie_header, query, &state.token);
    if !authed {
        let mut stream = reader.into_inner();
        send_response(&mut stream, "401 Unauthorized", "text/plain", b"Unauthorized");
        return;
    }

    // WebSocket upgrade
    if method == "GET" && path == "/ws" && upgrade_ws && !ws_key.is_empty() {
        let accept = ws::compute_accept_key(&ws_key);
        let mut stream = reader.into_inner();
        let resp = format!(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {}\r\n\r\n",
            accept
        );
        if stream.write_all(resp.as_bytes()).is_err() {
            return;
        }
        if let Ok(writer_clone) = stream.try_clone() {
            state.ws_clients.lock().unwrap().push(writer_clone);
        }
        loop {
            match ws::read_frame(&mut stream) {
                Ok(ws::WsFrame::Text(txt)) => {
                    if !txt.trim().is_empty() {
                        state.push_clip(txt, false);
                    }
                }
                Ok(ws::WsFrame::Ping(data)) => {
                    let _ = ws::write_pong_frame(&mut stream, &data);
                }
                Ok(ws::WsFrame::Close) | Err(_) => break,
                Ok(ws::WsFrame::Ignore) => {}
            }
        }
        return;
    }

    // Status
    if method == "GET" && path == "/api/status" {
        let mut stream = reader.into_inner();
        send_response(&mut stream, "200 OK", "application/json", b"{\"ok\":true}");
        return;
    }

    // Streaming file upload (PC -> Phone)
    if method == "PUT" && path == "/api/upload" {
        let raw_name = query_param(query, "name").unwrap_or_else(|| "upload.bin".to_string());
        let decoded_name = percent_decode(&raw_name);
        let safe_name = sanitize_filename(&decoded_name);
        let dest_path = unique_path(&state.upload_dir, &safe_name);
        let final_name = dest_path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| safe_name.clone());

        let mut file = match File::create(&dest_path) {
            Ok(f) => f,
            Err(_) => {
                let mut stream = reader.into_inner();
                send_response(&mut stream, "500 Internal Server Error", "text/plain", b"Cannot create file");
                return;
            }
        };

        let mut remaining = content_length;
        let mut buf = vec![0u8; CHUNK_SIZE];
        let mut written: u64 = 0;
        let mut ok = true;

        while remaining > 0 {
            let to_read = (remaining as usize).min(CHUNK_SIZE);
            match reader.read(&mut buf[..to_read]) {
                Ok(0) => {
                    ok = false;
                    break;
                }
                Ok(n) => {
                    if file.write_all(&buf[..n]).is_err() {
                        ok = false;
                        break;
                    }
                    remaining -= n as u64;
                    written += n as u64;
                }
                Err(_) => {
                    ok = false;
                    break;
                }
            }
        }
        let _ = file.flush();
        let mut stream = reader.into_inner();
        if ok {
            state.emit_event(&format!(
                "{{\"event\":\"uploaded\",\"name\":\"{}\",\"path\":\"{}\",\"size\":{}}}",
                json_escape(&final_name),
                json_escape(&dest_path.to_string_lossy()),
                written
            ));
            send_response(&mut stream, "200 OK", "application/json", b"{\"ok\":true}");
        } else {
            let _ = fs::remove_file(&dest_path);
            send_response(&mut stream, "400 Bad Request", "text/plain", b"Incomplete upload");
        }
        return;
    }

    // List shared files (Phone -> PC)
    if method == "GET" && path == "/api/files" {
        let mut items = Vec::new();
        if let Ok(entries) = fs::read_dir(&state.share_dir) {
            for entry in entries.flatten() {
                if let Ok(meta) = entry.metadata() {
                    if meta.is_file() {
                        let name = entry.file_name().to_string_lossy().into_owned();
                        items.push(format!(
                            "{{\"name\":\"{}\",\"size\":{}}}",
                            json_escape(&name),
                            meta.len()
                        ));
                    }
                }
            }
        }
        let json = format!("[{}]", items.join(","));
        let mut stream = reader.into_inner();
        send_response(&mut stream, "200 OK", "application/json; charset=utf-8", json.as_bytes());
        return;
    }

    // Download shared file (Phone -> PC)
    if method == "GET" {
        if let Some(enc_name) = path.strip_prefix("/api/download/") {
            let name = sanitize_filename(&percent_decode(enc_name));
            let file_path = state.share_dir.join(&name);
            let mut stream = reader.into_inner();
            if let Ok(mut f) = File::open(&file_path) {
                let len = f.metadata().map(|m| m.len()).unwrap_or(0);
                let hdr = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment; filename=\"{}\"\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    name.replace('"', "_"),
                    len
                );
                if stream.write_all(hdr.as_bytes()).is_ok() {
                    let mut buf = vec![0u8; CHUNK_SIZE];
                    while let Ok(n) = f.read(&mut buf) {
                        if n == 0 {
                            break;
                        }
                        if stream.write_all(&buf[..n]).is_err() {
                            break;
                        }
                    }
                    let _ = stream.flush();
                }
            } else {
                send_response(&mut stream, "404 Not Found", "text/plain", b"Not Found");
            }
            return;
        }
    }

    // Clipboard REST fallback
    if method == "GET" && path == "/api/clipboard" {
        let clips = state.clips.lock().unwrap();
        let items: Vec<String> = clips
            .iter()
            .map(|c| format!("\"{}\"", json_escape(c)))
            .collect();
        let json = format!("[{}]", items.join(","));
        let mut stream = reader.into_inner();
        send_response(&mut stream, "200 OK", "application/json; charset=utf-8", json.as_bytes());
        return;
    }

    if method == "POST" && path == "/api/clipboard" {
        let mut body = vec![0u8; content_length.min(256 * 1024) as usize];
        let _ = reader.read_exact(&mut body);
        let text = String::from_utf8_lossy(&body).trim().to_string();
        if !text.is_empty() {
            state.push_clip(text, false);
        }
        let mut stream = reader.into_inner();
        send_response(&mut stream, "200 OK", "application/json", b"{\"ok\":true}");
        return;
    }

    let mut stream = reader.into_inner();
    send_response(&mut stream, "404 Not Found", "text/plain", b"Not Found");
}

fn send_response(stream: &mut TcpStream, status: &str, content_type: &str, body: &[u8]) {
    let hdr = format!(
        "HTTP/1.1 {}\r\nContent-Type: {}\r\nContent-Length: {}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
        status,
        content_type,
        body.len()
    );
    let _ = stream.write_all(hdr.as_bytes());
    let _ = stream.write_all(body);
    let _ = stream.flush();
}

fn is_authorized(cookie_header: &str, query: &str, token: &str) -> bool {
    if let Some(t) = query_param(query, "t") {
        if t == token {
            return true;
        }
    }
    for part in cookie_header.split(';') {
        if let Some((k, v)) = part.trim().split_once('=') {
            if k.trim() == "dc_auth" && v.trim() == token {
                return true;
            }
        }
    }
    false
}

fn query_param(query: &str, key: &str) -> Option<String> {
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == key {
                return Some(v.to_string());
            }
        }
    }
    None
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(h), Some(l)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((h << 4) | l);
                i += 3;
                continue;
            }
        }
        if bytes[i] == b'+' {
            out.push(b' ');
        } else {
            out.push(bytes[i]);
        }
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

fn sanitize_filename(name: &str) -> String {
    let base = name
        .rsplit(|c| c == '/' || c == '\\')
        .next()
        .unwrap_or("file.bin");
    let cleaned: String = base
        .chars()
        .filter(|&c| c != '\0' && c != '/' && c != '\\' && c != '\r' && c != '\n')
        .collect();
    let trimmed = cleaned.trim().trim_start_matches('.');
    if trimmed.is_empty() {
        "file.bin".to_string()
    } else {
        trimmed.to_string()
    }
}

fn unique_path(dir: &Path, name: &str) -> PathBuf {
    let candidate = dir.join(name);
    if !candidate.exists() {
        return candidate;
    }
    let (stem, ext) = match name.rfind('.') {
        Some(idx) if idx > 0 => (&name[..idx], &name[idx..]),
        _ => (name, ""),
    };
    for n in 1..10000 {
        let p = dir.join(format!("{} ({}){}", stem, n, ext));
        if !p.exists() {
            return p;
        }
    }
    dir.join(format!("{}_dup{}", stem, ext))
}

fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {}
            c => out.push(c),
        }
    }
    out
}
