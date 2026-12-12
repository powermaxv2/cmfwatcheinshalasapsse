// CMF Hub: music on the watch speaker, voice memos sent to the phone, hotspot control. Phone side: android/.
// Everything that needs the Api lives in `mod device`; `logic.rs` is pure and tested on the host.
#![cfg_attr(any(target_os = "none", wp2_sim), no_main, cfg_attr(target_os = "none", no_std))]

#[cfg_attr(not(target_os = "none"), allow(dead_code))]
mod logic;
#[cfg(any(target_os = "none", wp2_sim))]
mod ui;

#[cfg(not(any(target_os = "none", wp2_sim)))]
fn main() {}

#[cfg(any(target_os = "none", wp2_sim))]
mod device {
    use crate::logic::*;
    use cmf_wp2_app::adpcm;
    use cmf_wp2_app::mic::Voice;
    use crate::ui::{Action, Screen, Ui, View};
    use cmf_wp2_app::{Api, BUTTON, CROWN, LV, PAUSE, RESUME, TOUCH_DOWN};

    cmf_wp2_app::entry!(main);
    cmf_wp2_app::app_icon!();
    cmf_wp2_app::app_features!(cmf_wp2_app::WIDGET);

    const fn rgb(r: u32, g: u32, b: u32) -> u16 {
        ((r >> 3) << 11 | (g >> 2) << 5 | b >> 3) as u16
    }
    const BG: u16 = 0x0000;
    const FG: u16 = 0xFFFF;
    const DIM: u16 = 0x8410;
    const RED: u16 = rgb(255, 45, 45);
    const PANEL: u16 = 0x2124;
    const GREEN: u16 = rgb(60, 220, 110);

    const RING: usize = 48;
    const PRIME_FIRST: usize = 24;
    const PRIME_AGAIN: usize = 16;
    const BLOCK_MAX: usize = 126;
    const WBUF: usize = 16 * 123;
    const MAX_REC_BYTES: u32 = 1_200_000; // about 5 minutes of 8 kHz ADPCM
    const WINDOW: u32 = 16 * CHUNK as u32;
    const HZ: u16 = 31;

    static mut RING_DATA: [[u8; BLOCK_MAX]; RING] = [[0; BLOCK_MAX]; RING];
    static mut RING_LEN: [u8; RING] = [0; RING];
    static mut DEC: [u8; 512] = [0; 512];
    static mut UP: [u8; 768] = [0; 768];
    static mut MSG: [u8; 128] = [0; 128];
    static mut OUT: [u8; 128] = [0; 128];
    static mut SAMPLES: [i16; 240] = [0; 240];
    static mut WRITE: [u8; WBUF] = [0; WBUF];
    static mut CHUNKBUF: [u8; CHUNK] = [0; CHUNK];
    static mut BLOB: [u8; INDEX_LEN] = [0; INDEX_LEN];

    macro_rules! st {
        ($n:ident) => {
            unsafe { &mut *core::ptr::addr_of_mut!($n) }
        };
    }

    #[derive(Clone, Copy)]
    struct Client {
        secs: u32,
        len: u8,
        name: [u8; 20],
    }

    struct App {
        api: &'static Api,
        tab: u8,
        screen: Screen,
        phone_heard: bool,
        last_hello: u32,
        crown_acc: i16,
        dirty: bool,
        last_draw: u32,
        status: &'static str,
        // music
        titles: [[u8; 28]; 8],
        title_len: [u8; 8],
        list_n: u8,
        list_off: u16,
        list_total: u16,
        state: u8, // 0 stopped, 1 playing, 2 paused
        playing_title: [u8; 40],
        playing_len: u8,
        volume: u8,
        audio_open: bool,
        audio_primed: bool,
        audio_started: bool,
        closing: bool,
        head: usize,
        tail: usize,
        count: usize,
        up_len: usize,
        up_pos: usize,
        ups: Upsampler,
        smooth: Smooth,
        consumed: u16,
        since_credit: u8,
        last_credit: u32,
        // recorder
        recording: bool,
        voice: Option<Voice>,
        enc: adpcm::State,
        ns: usize,
        wn: usize,
        rec_id: u16,
        rec_bytes: u32,
        rec_crc: u32,
        rec_start: u32,
        rec_level: i32,
        index: Index,
        tx_id: u16,
        tx_off: u32,
        tx_acked: u32,
        tx_total: u32,
        tx_crc: u32,
        tx_end_sent: bool,
        tx_last_ack: u32,
        tx_retries: u8,
        // hotspot
        hs_known: bool,
        hs_on: bool,
        hs_busy: bool,
        hs_busy_at: u32,
        hs_backend: u8,
        hs_n: u8,
        hs_dur: u32,
        hs_kb: u32,
        hs_limit_kb: u32,
        hs_alert: u8,
        hs_last_req: u32,
        clients: [Client; 8],
        client_n: usize,
        scroll: usize,
        vib_off: Option<u32>,
    }

    static mut APP: Option<App> = None;
    static mut UI: Option<Ui> = None;

    fn new_app(api: &'static Api) -> App {
        App {
            api,
            tab: 0,
            screen: Screen::Home,
            phone_heard: false,
            last_hello: 0,
            crown_acc: 0,
            dirty: true,
            last_draw: 0,
            status: "",
            titles: [[0; 28]; 8],
            title_len: [0; 8],
            list_n: 0,
            list_off: 0,
            list_total: 0,
            state: 0,
            playing_title: [0; 40],
            playing_len: 0,
            volume: 55,
            audio_open: false,
            audio_primed: false,
            audio_started: false,
            closing: false,
            head: 0,
            tail: 0,
            count: 0,
            up_len: 0,
            up_pos: 0,
            ups: Upsampler::new(),
            smooth: Smooth::new(),
            consumed: 0,
            since_credit: 0,
            last_credit: 0,
            recording: false,
            voice: None,
            enc: adpcm::State { predictor: 0, index: 0 },
            ns: 0,
            wn: 0,
            rec_id: 0,
            rec_bytes: 0,
            rec_crc: 0,
            rec_start: 0,
            rec_level: 0,
            index: Index::new(),
            tx_id: 0,
            tx_off: 0,
            tx_acked: 0,
            tx_total: 0,
            tx_crc: 0,
            tx_end_sent: false,
            tx_last_ack: 0,
            tx_retries: 0,
            hs_known: false,
            hs_on: false,
            hs_busy: false,
            hs_busy_at: 0,
            hs_backend: 0,
            hs_n: 0,
            hs_dur: 0,
            hs_kb: 0,
            hs_limit_kb: 0,
            hs_alert: 0,
            hs_last_req: 0,
            clients: [Client { secs: 0, len: 0, name: [0; 20] }; 8],
            client_n: 0,
            scroll: 0,
            vib_off: None,
        }
    }

    fn put(dst: &mut [u8], src: &[u8]) -> u8 {
        let n = src.len().min(dst.len());
        dst[..n].copy_from_slice(&src[..n]);
        n as u8
    }

    fn txt(b: &[u8]) -> &str {
        core::str::from_utf8(b).unwrap_or("?")
    }

    impl App {
        // ---------- phone link ----------
        fn send(&self, cmd: u8, body: &[u8]) -> bool {
            let out = st!(OUT);
            let n = frame(out, cmd, body);
            self.api.send(&out[..n]) >= 0
        }

        fn on_msg(&mut self, m: &[u8]) {
            let Some((cmd, b)) = parse(m) else { return };
            if !self.phone_heard {
                self.phone_heard = true;
                self.dirty = true;
            }
            match cmd {
                ITEM => {
                    if let (Some(idx), Some(total)) = (u16le(b, 0), u16le(b, 2)) {
                        let slot = (idx.wrapping_sub(self.list_off)) as usize;
                        if total == 0 {
                            self.list_n = 0;
                        } else if slot < 8 {
                            self.title_len[slot] = put(&mut self.titles[slot], &b[4..]);
                            self.list_n = self.list_n.max(slot as u8 + 1);
                        }
                        self.list_total = total;
                        self.dirty = true;
                    }
                }
                OPEN => { self.open_track(b); if self.audio_open { self.screen = Screen::MusicPlay; } }
                ADPCM => {
                    if b.len() > 2 && self.count < RING && self.audio_open {
                        let blk = &b[2..];
                        if blk.len() <= BLOCK_MAX {
                            st!(RING_DATA)[self.head][..blk.len()].copy_from_slice(blk);
                            st!(RING_LEN)[self.head] = blk.len() as u8;
                            self.head = (self.head + 1) % RING;
                            self.count += 1;
                        }
                    }
                }
                CLOSE => self.closing = true,
                STATE => {
                    if let Some(&s) = b.first() {
                        self.state = s;
                        if s == 0 && self.screen == Screen::MusicPlay {
                            self.screen = Screen::MusicList;
                        }
                        if b.len() > 1 {
                            self.playing_len = put(&mut self.playing_title, &b[1..]);
                        }
                        self.dirty = true;
                    }
                }
                REC_ACK => self.on_ack(b),
                HS_STATE => {
                    if b.len() >= 20 {
                        let on = b[0] != 0;
                        let backend = b[1];
                        let n = b[2];
                        let dur = u32le(b, 3).unwrap_or(0);
                        let kb = u32le(b, 7).unwrap_or(0);
                        let lim = u32le(b, 11).unwrap_or(0);
                        let alert = b[19];
                        let changed = !self.hs_known
                            || on != self.hs_on
                            || backend != self.hs_backend
                            || n != self.hs_n
                            || dur != self.hs_dur
                            || kb != self.hs_kb
                            || lim != self.hs_limit_kb
                            || alert != self.hs_alert;
                        let prev_on = self.hs_on;
                        self.hs_known = true;
                        self.hs_on = on;
                        self.hs_backend = backend;
                        self.hs_n = n;
                        self.hs_dur = dur;
                        self.hs_kb = kb;
                        self.hs_limit_kb = lim;
                        if alert != 0 && self.hs_alert == 0 {
                            self.api.vibrate(500, HZ);
                            self.vib_off = Some(self.api.now().wrapping_add(300));
                        }
                        self.hs_alert = alert;
                        let was_busy = self.hs_busy;
                        if self.hs_busy && (on != prev_on || self.api.now().wrapping_sub(self.hs_busy_at) > 1500) {
                            self.hs_busy = false;
                        }
                        self.client_n = self.client_n.min(n as usize);
                        if was_busy && !self.hs_busy { self.dirty = true; }
                        if changed {
                            self.dirty = true;
                        }
                    }
                }
                HS_CLIENT => {
                    if b.len() > 6 && (b[0] as usize) < 8 {
                        let c = &mut self.clients[b[0] as usize];
                        c.secs = u32le(b, 2).unwrap_or(0);
                        c.len = put(&mut c.name, &b[6..]);
                        self.client_n = self.client_n.max(b[0] as usize + 1);
                        self.dirty = true;
                    }
                }
                _ => {}
            }
        }

        // ---------- music ----------
        fn open_track(&mut self, b: &[u8]) {
            self.reset_audio();
            if self.api.audio_open(16) < 0 {
                self.status = "Haut-parleur indisponible";
                self.send(CTRL, &[CTRL_STOP]);
                return;
            }
            self.api.audio_volume(100);
            self.audio_open = true;
            self.state = 1;
            self.playing_len = put(&mut self.playing_title, b.get(1..).unwrap_or(&[]));
            self.status = "";
            self.dirty = true;
        }

        fn reset_audio(&mut self) {
            if self.audio_open {
                self.api.audio_close();
            }
            self.audio_open = false;
            self.audio_primed = false;
            self.audio_started = false;
            self.closing = false;
            self.head = 0;
            self.tail = 0;
            self.count = 0;
            self.up_len = 0;
            self.up_pos = 0;
            self.ups = Upsampler::new();
            self.smooth = Smooth::new();
            self.consumed = 0;
            self.since_credit = 0;
        }

        fn stop_music(&mut self) {
            self.reset_audio();
            self.state = 0;
            self.dirty = true;
        }

        fn decode_next(&mut self) {
            let len = st!(RING_LEN)[self.tail] as usize;
            let dec = st!(DEC);
            let n = adpcm::decode_block(&st!(RING_DATA)[self.tail][..len], dec);
            self.tail = (self.tail + 1) % RING;
            self.count -= 1;
            self.consumed = self.consumed.wrapping_add(1);
            self.since_credit += 1;
            let gain = gain_q15(self.volume);
            let up = st!(UP);
            let mut w = 0usize;
            let (ups, smooth) = (&mut self.ups, &mut self.smooth);
            for s in dec[..n].chunks_exact(2) {
                ups.push(i16::from_le_bytes([s[0], s[1]]), |o| {
                    if w + 2 <= up.len() {
                        let v = apply_gain(smooth.run(o), gain);
                        up[w..w + 2].copy_from_slice(&v.to_le_bytes());
                        w += 2;
                    }
                });
            }
            self.up_len = w;
            self.up_pos = 0;
        }

        fn audio_step(&mut self) {
            if !self.audio_open {
                return;
            }
            if !self.audio_primed {
                let need = if self.audio_started { PRIME_AGAIN } else { PRIME_FIRST };
                if self.count >= need || (self.closing && self.count > 0) {
                    self.audio_primed = true;
                    self.audio_started = true;
                }
            }
            if self.audio_primed {
                for _ in 0..12 {
                    if self.up_pos >= self.up_len {
                        if self.count == 0 {
                            if !self.closing {
                                self.audio_primed = false;
                            }
                            break;
                        }
                        self.decode_next();
                        continue;
                    }
                    let n = self.api.audio_write(&st!(UP)[self.up_pos..self.up_len]);
                    if n <= 0 {
                        break;
                    }
                    let take = (n as usize) & !1;
                    if take == 0 {
                        break;
                    }
                    self.up_pos = (self.up_pos + take).min(self.up_len);
                }
            }
            let now = self.api.now();
            if self.since_credit >= 4 || now.wrapping_sub(self.last_credit) > 150 {
                let c = self.consumed.to_le_bytes();
                if self.send(CREDIT, &[c[0], c[1], (RING - self.count) as u8]) {
                    self.since_credit = 0;
                    self.last_credit = now;
                }
            }
            if self.closing && self.count == 0 && self.up_pos >= self.up_len && self.api.audio_queued() <= 0 {
                self.stop_music();
                self.send(LIST_REQ, &self.list_off.to_le_bytes());
            }
        }

        // ---------- recorder ----------
        fn start_recording(&mut self) {
            if self.index.n as usize >= MAX_MEMOS {
                self.status = "Trop de vocaux en attente";
                self.dirty = true;
                return;
            }
            if self.state != 0 {
                self.send(CTRL, &[CTRL_STOP]);
                self.stop_music();
            }
            let (voice, rc) = Voice::start(self.api);
            if rc < 0 {
                self.status = "Micro indisponible";
                self.dirty = true;
                return;
            }
            self.rec_id = self.index.next_id;
            self.api.file_delete(rec_name(self.rec_id).as_str());
            self.voice = Some(voice);
            self.enc = adpcm::State { predictor: 0, index: 0 };
            self.ns = 0;
            self.wn = 0;
            self.rec_bytes = 0;
            self.rec_crc = 0;
            self.rec_start = self.api.now();
            self.recording = true;
            self.status = "";
            self.dirty = true;
        }

        fn rec_step(&mut self) {
            let Some(mut voice) = self.voice.take() else { return };
            let (mut ns, mut wn, mut enc) = (self.ns, self.wn, self.enc);
            let samples = st!(SAMPLES);
            let wbuf = st!(WRITE);
            let rc = voice.pump(self.api, |s| {
                samples[ns] = s;
                ns += 1;
                if ns == samples.len() {
                    ns = 0;
                    if wn + 123 <= WBUF {
                        wn += adpcm::encode_block(&mut enc, samples, &mut wbuf[wn..]);
                    }
                }
            });
            self.rec_level = self.rec_level.max(voice.take_level());
            self.ns = ns;
            self.enc = enc;
            self.voice = Some(voice);
            if wn > 0 {
                self.rec_crc = crc32_update(self.rec_crc, &wbuf[..wn]);
                let name = rec_name(self.rec_id);
                if self.api.file_write(name.as_str(), &wbuf[..wn], true) < 0 {
                    self.status = "Stockage plein";
                    self.finish_recording();
                    return;
                }
                self.rec_bytes += wn as u32;
                self.wn = 0;
            }
            if rc < 0 || self.rec_bytes >= MAX_REC_BYTES {
                self.finish_recording();
            }
        }

        fn finish_recording(&mut self) {
            if !self.recording {
                return;
            }
            Voice::stop(self.api);
            self.voice = None;
            self.recording = false;
            let secs = (self.api.now().wrapping_sub(self.rec_start) / 1000).min(65535) as u16;
            if self.rec_bytes > 0 {
                let m = Memo { id: self.rec_id, secs, bytes: self.rec_bytes, crc: self.rec_crc };
                if self.index.add(m) {
                    self.index.next_id = self.index.next_id.wrapping_add(1).max(1);
                    self.save_index();
                    self.start_tx();
                } else {
                    self.api.file_delete(rec_name(self.rec_id).as_str());
                }
            } else {
                self.api.file_delete(rec_name(self.rec_id).as_str());
            }
            self.dirty = true;
        }

        fn save_index(&self) {
            let b = st!(BLOB);
            self.index.encode(b);
            self.api.save(&b[..]);
        }

        // ---------- memo transfer ----------
        fn start_tx(&mut self) {
            if self.tx_id != 0 || self.index.n == 0 {
                return;
            }
            let m = self.index.memos[0];
            self.tx_id = m.id;
            self.tx_off = 0;
            self.tx_acked = 0;
            self.tx_total = m.bytes;
            self.tx_crc = m.crc;
            self.tx_end_sent = false;
            self.tx_retries = 0;
            self.tx_last_ack = self.api.now();
            self.send_meta();
        }

        fn send_meta(&self) -> bool {
            let m = self.index.find(self.tx_id).unwrap_or_default();
            let mut b = [0u8; 12];
            b[..2].copy_from_slice(&m.id.to_le_bytes());
            b[2..4].copy_from_slice(&m.secs.to_le_bytes());
            b[4..8].copy_from_slice(&m.bytes.to_le_bytes());
            b[8..].copy_from_slice(&m.crc.to_le_bytes());
            self.send(REC_META, &b)
        }

        fn on_ack(&mut self, b: &[u8]) {
            let (Some(id), Some(next), Some(&status)) = (u16le(b, 0), u32le(b, 2), b.get(6)) else { return };
            if id != self.tx_id {
                return;
            }
            self.tx_last_ack = self.api.now();
            self.tx_retries = 0;
            match status {
                0 => self.tx_acked = self.tx_acked.max(next.min(self.tx_total)),
                1 => {
                    self.api.file_delete(rec_name(id).as_str());
                    self.index.remove(id);
                    self.save_index();
                    self.tx_id = 0;
                    self.start_tx();
                }
                2 => {
                    self.tx_acked = next.min(self.tx_total);
                    self.tx_off = self.tx_acked;
                    self.tx_end_sent = false;
                }
                _ => self.tx_id = 0, // the phone refused it: the file stays, "Envoyer" tries again
            }
            self.dirty = true;
        }

        fn tx_step(&mut self) {
            if self.tx_id == 0 {
                return;
            }
            let now = self.api.now();
            if now.wrapping_sub(self.tx_last_ack) > 6000 {
                self.tx_retries += 1;
                if self.tx_retries > 5 {
                    self.tx_id = 0; // phone away: stays on the watch, retried at the next start or tap
                    self.dirty = true;
                    return;
                }
                self.tx_last_ack = now;
                self.tx_off = self.tx_acked;
                self.tx_end_sent = false;
                self.send_meta();
                return;
            }
            let name = rec_name(self.tx_id);
            for _ in 0..4 {
                if self.tx_off >= self.tx_total {
                    if !self.tx_end_sent {
                        let mut b = [0u8; 10];
                        b[..2].copy_from_slice(&self.tx_id.to_le_bytes());
                        b[2..6].copy_from_slice(&self.tx_total.to_le_bytes());
                        b[6..].copy_from_slice(&self.tx_crc.to_le_bytes());
                        self.tx_end_sent = self.send(REC_END, &b);
                    }
                    return;
                }
                if self.tx_off - self.tx_acked >= WINDOW {
                    return;
                }
                let want = (self.tx_total - self.tx_off).min(CHUNK as u32) as usize;
                let chunk = &mut st!(CHUNKBUF)[..want];
                let n = self.api.file_read(name.as_str(), self.tx_off as usize, chunk);
                if n <= 0 {
                    self.tx_id = 0;
                    self.status = "Fichier vocal illisible";
                    self.dirty = true;
                    return;
                }
                let mut b = [0u8; 6 + CHUNK];
                b[..2].copy_from_slice(&self.tx_id.to_le_bytes());
                b[2..6].copy_from_slice(&self.tx_off.to_le_bytes());
                b[6..6 + n as usize].copy_from_slice(&chunk[..n as usize]);
                if !self.send(REC_CHUNK, &b[..6 + n as usize]) {
                    return;
                }
                self.tx_off += n as u32;
            }
        }

        // ---------- input ----------
        fn touch(&mut self, x: i16, y: i16) {
            if y < 100 {
                let t = if x < 190 { 0 } else if x < 276 { 1 } else { 2 };
                if t != self.tab {
                    self.tab = t;
                    self.scroll = 0;
                    if t == 0 && self.list_n == 0 {
                        self.send(LIST_REQ, &self.list_off.to_le_bytes());
                    }
                    if t == 2 {
                        self.send(HS_REQ, &[0]);
                        self.hs_last_req = self.api.now();
                    }
                    self.dirty = true;
                }
                return;
            }
            match self.tab {
                0 => self.touch_music(x, y),
                1 => self.touch_rec(x, y),
                _ => {
                    if inside(x, y, 133, 140, 200, 60) {
                        self.send(HS_TOGGLE, &[2]);
                    }
                }
            }
        }

        fn touch_music(&mut self, x: i16, y: i16) {
            if self.state == 0 {
                for i in 0..(self.list_n as usize).min(4) {
                    if inside(x, y, 70, 134 + 46 * i as i16, 326, 40) {
                        let idx = self.list_off + i as u16;
                        self.send(PLAY, &idx.to_le_bytes());
                        return;
                    }
                }
                if y >= 330 && y < 372 {
                    if x < 166 && self.list_off >= 4 {
                        self.page(self.list_off - 4);
                    } else if x > 300 && self.list_off + 4 < self.list_total {
                        self.page(self.list_off + 4);
                    } else if (173..293).contains(&x) {
                        self.send(CTRL, &[CTRL_CAPTURE]);
                    }
                }
            } else {
                if inside(x, y, 90, 210, 80, 70) {
                    self.send(CTRL, &[CTRL_PREV]);
                } else if inside(x, y, 193, 210, 80, 70) {
                    self.send(CTRL, &[CTRL_PAUSE]);
                } else if inside(x, y, 296, 210, 80, 70) {
                    self.send(CTRL, &[CTRL_NEXT]);
                } else if inside(x, y, 173, 360, 120, 36) {
                    self.send(CTRL, &[CTRL_STOP]);
                    self.stop_music();
                }
            }
        }

        fn page(&mut self, off: u16) {
            self.list_off = off;
            self.list_n = 0;
            self.send(LIST_REQ, &off.to_le_bytes());
            self.dirty = true;
        }

        fn touch_rec(&mut self, x: i16, y: i16) {
            if inside(x, y, 183, 150, 100, 100) {
                if self.recording {
                    self.finish_recording();
                } else {
                    self.start_recording();
                }
            } else if !self.recording && self.index.n > 0 && inside(x, y, 153, 330, 160, 40) {
                self.tx_id = 0;
                self.start_tx();
                self.dirty = true;
            }
        }

        fn go(&mut self, scr: Screen) {
            self.screen = scr;
            self.crown_acc = 0;
            match scr {
                Screen::MusicList => {
                    self.tab = 0;
                    if self.state != 0 {
                        self.screen = Screen::MusicPlay;
                    } else if self.list_n == 0 {
                        self.send(LIST_REQ, &self.list_off.to_le_bytes());
                    }
                }
                Screen::MusicPlay => { self.tab = 0; }
                Screen::Rec => { self.tab = 1; }
                Screen::Hotspot => {
                    self.tab = 2;
                    self.send(HS_REQ, &[0]);
                    self.hs_last_req = self.api.now();
                }
                Screen::Home => {
                    self.send(HS_REQ, &[0]);
                    self.hs_last_req = self.api.now();
                }
            }
            self.dirty = true;
        }

        fn crown(&mut self, d: i16) {
            // In LVGL mode, stock::page + b.knob(page) handles smooth native scrolling on Home, MusicList, Hotspot.
            // We ONLY intercept crown for MusicPlay volume, with a 3-detent accumulator so it is never jumpy.
            if st!(UI).is_some() {
                if self.screen == Screen::MusicPlay && d != 0 {
                    self.crown_acc = self.crown_acc.saturating_add(d);
                    let steps = self.crown_acc / 3;
                    if steps != 0 {
                        self.crown_acc -= steps * 3;
                        self.volume = (i16::from(self.volume) + steps * 5).clamp(0, 100) as u8;
                        self.dirty = true;
                    }
                }
                return;
            }
            if self.tab == 0 && self.state != 0 {
                self.volume = (i16::from(self.volume) + d * 4).clamp(0, 100) as u8;
                self.dirty = true;
            }
        }

        fn on_action(&mut self, a: Action) {
            match a {
                Action::Open(scr) => self.go(scr),
                Action::Back => {
                    if self.screen == Screen::MusicPlay {
                        self.go(Screen::Home);
                    } else {
                        self.go(Screen::Home);
                    }
                }
                Action::RetryLink => {
                    self.send(HELLO, &[1]);
                    self.send(HS_REQ, &[0]);
                    self.send(LIST_REQ, &self.list_off.to_le_bytes());
                    self.last_hello = self.api.now();
                }
                Action::PlayRow(i) if i < self.list_n as usize => {
                    let idx = self.list_off + i as u16;
                    self.send(PLAY, &idx.to_le_bytes());
                }
                Action::PrevPage if self.list_off >= 8 => self.page(self.list_off - 8),
                Action::NextPage if self.list_off + 8 < self.list_total => self.page(self.list_off + 8),
                Action::PrevTrack => { self.send(CTRL, &[CTRL_PREV]); }
                Action::PlayPause => { self.send(CTRL, &[CTRL_PAUSE]); }
                Action::NextTrack => { self.send(CTRL, &[CTRL_NEXT]); }
                Action::StopMusic => {
                    self.send(CTRL, &[CTRL_STOP]);
                    self.stop_music();
                    self.screen = Screen::MusicList;
                    self.dirty = true;
                }
                Action::RecToggle => {
                    if self.recording { self.finish_recording(); } else { self.start_recording(); }
                }
                Action::RecSync if !self.recording && self.index.n > 0 => {
                    self.tx_id = 0;
                    self.start_tx();
                    self.dirty = true;
                }
                Action::HsToggle => {
                    if !self.phone_heard || !self.hs_known {
                        self.send(HELLO, &[1]);
                        self.send(HS_REQ, &[0]);
                    } else if !self.hs_busy {
                        let want: u8 = if self.hs_on { 0 } else { 1 };
                        self.hs_busy = true;
                        self.hs_busy_at = self.api.now();
                        self.send(HS_TOGGLE, &[want]);
                        self.dirty = true;
                    }
                    self.hs_last_req = self.api.now();
                }
                _ => {}
            }
        }

        // ---------- drawing ----------
        fn draw(&mut self) {
            if let Some(ui) = st!(UI).as_mut() {
                let titles = [
                    str_of(&self.titles[0], self.title_len[0]),
                    str_of(&self.titles[1], self.title_len[1]),
                    str_of(&self.titles[2], self.title_len[2]),
                    str_of(&self.titles[3], self.title_len[3]),
                    str_of(&self.titles[4], self.title_len[4]),
                    str_of(&self.titles[5], self.title_len[5]),
                    str_of(&self.titles[6], self.title_len[6]),
                    str_of(&self.titles[7], self.title_len[7]),
                ];
                let playing = str_of(&self.playing_title, self.playing_len);
                let mut cli_pairs = [("", 0u32); 8];
                let n_cli = self.client_n.min(8);
                for j in 0..n_cli {
                    let c = &self.clients[j];
                    cli_pairs[j] = (str_of(&c.name, c.len), c.secs);
                }
                let rec_secs = if self.recording {
                    self.api.now().wrapping_sub(self.rec_start) / 1000
                } else {
                    0
                };
                let tx_pct = if self.tx_id != 0 && self.tx_total > 0 {
                    ((self.tx_acked * 100) / self.tx_total).min(100) as u8
                } else {
                    0
                };
                let view = View {
                    screen: self.screen,
                    phone_heard: self.phone_heard,
                    status: self.status,
                    titles: &titles,
                    list_n: self.list_n.min(8),
                    list_off: self.list_off,
                    list_total: self.list_total,
                    state: self.state,
                    playing,
                    volume: self.volume,
                    recording: self.recording,
                    rec_secs,
                    rec_level: self.rec_level,
                    memos_n: self.index.n,
                    tx_active: self.tx_id != 0,
                    tx_pct,
                    hs_known: self.hs_known,
                    hs_on: self.hs_on,
                    hs_busy: self.hs_busy,
                    hs_backend: self.hs_backend,
                    hs_n: self.hs_n,
                    hs_dur: self.hs_dur,
                    hs_kb: self.hs_kb,
                    hs_limit_kb: self.hs_limit_kb,
                    hs_alert: self.hs_alert,
                    clients: &cli_pairs,
                    client_n: n_cli,
                };
                ui.sync(&view);
                self.dirty = false;
                self.last_draw = self.api.now();
                return;
            }
            let api = self.api;
            api.rect(0, 0, 466, 466, BG);
            let tabs = [("Music", 150), ("Micro", 233), ("Spot", 316)];
            for (i, (name, cx)) in tabs.iter().enumerate() {
                let on = i as u8 == self.tab;
                api.text(*cx - 8 * name.len() as i16, 58, name, if on { FG } else { DIM });
                if on {
                    api.rect(*cx - 36, 84, 72, 3, RED);
                }
            }
            match self.tab {
                0 => self.draw_music(),
                1 => self.draw_rec(),
                _ => self.draw_hotspot(),
            }
            if !self.status.is_empty() {
                center(api, 410, self.status, RED);
            }
            api.show();
            self.dirty = false;
            self.last_draw = api.now();
        }

        fn draw_music(&self) {
            let api = self.api;
            center(api, 104, "Musique", DIM);
            if self.state == 0 {
                if self.list_n == 0 {
                    center(api, 190, "Aucune liste", FG);
                    center(api, 220, "Ouvre CMF Hub sur", DIM);
                    center(api, 244, "le telephone", DIM);
                }
                for i in 0..(self.list_n as usize).min(4) {
                    let y = 134 + 46 * i as i16;
                    api.rect(70, y, 326, 40, PANEL);
                    api.text(84, y + 12, txt(&self.titles[i][..self.title_len[i] as usize]), FG);
                }
                button(api, 100, 330, 60, 40, PANEL, "<", FG);
                button(api, 173, 330, 120, 40, RED, "Son tel", FG);
                button(api, 306, 330, 60, 40, PANEL, ">", FG);
                let mut t = Text::<24>::new();
                t.num(u32::from(self.list_off) + 1).str("-").num((u32::from(self.list_off) + 4).min(u32::from(self.list_total)))
                    .str("/").num(u32::from(self.list_total));
                center(api, 382, t.as_str(), DIM);
            } else {
                center(api, 140, txt(&self.playing_title[..(self.playing_len as usize).min(22)]), FG);
                center(api, 170, if self.state == 2 { "Pause" } else { "Lecture" }, DIM);
                button(api, 90, 210, 80, 70, PANEL, "<<", FG);
                button(api, 193, 210, 80, 70, RED, if self.state == 2 { "PLAY" } else { "||" }, FG);
                button(api, 296, 210, 80, 70, PANEL, ">>", FG);
                let mut t = Text::<16>::new();
                t.str("Vol ").num(u32::from(self.volume)).str("%");
                center(api, 296, t.as_str(), FG);
                api.rect(113, 326, 240, 10, PANEL);
                api.rect(113, 326, 240 * u16::from(self.volume) / 100, 10, RED);
                button(api, 173, 360, 120, 36, PANEL, "Stop", FG);
            }
        }

        fn draw_rec(&self) {
            let api = self.api;
            center(api, 104, "Dictaphone", DIM);
            if self.recording {
                api.rect(183, 150, 100, 100, RED);
                center(api, 192, "STOP", FG);
                let mut t = Text::<16>::new();
                clock(&mut t, self.api.now().wrapping_sub(self.rec_start) / 1000);
                center(api, 270, t.as_str(), FG);
                let lvl = (self.rec_level.min(32767) * 200 / 32767) as u16;
                api.rect(133, 304, 200, 8, PANEL);
                api.rect(133, 304, lvl, 8, GREEN);
                center(api, 330, "max 5:00", DIM);
            } else {
                api.rect(183, 150, 100, 100, RED);
                center(api, 192, "REC", FG);
                if self.index.n > 0 {
                    let mut t = Text::<24>::new();
                    t.str("En attente: ").num(u32::from(self.index.n));
                    center(api, 270, t.as_str(), FG);
                    if self.tx_id != 0 && self.tx_total > 0 {
                        let mut p = Text::<24>::new();
                        p.str("Envoi ").num(self.tx_acked * 100 / self.tx_total).str("%");
                        center(api, 300, p.as_str(), GREEN);
                    } else {
                        button(api, 153, 330, 160, 40, PANEL, "Envoyer", FG);
                    }
                } else {
                    center(api, 280, "Envoye au telephone", DIM);
                    center(api, 304, "a l'arret", DIM);
                }
            }
        }

        fn draw_hotspot(&self) {
            let api = self.api;
            center(api, 104, "Point d'acces", DIM);
            if !self.hs_known {
                center(api, 210, "En attente du", DIM);
                center(api, 234, "telephone...", DIM);
                button(api, 133, 140, 200, 60, PANEL, "Demander", FG);
                return;
            }
            if self.hs_on {
                button(api, 133, 140, 200, 60, RED, "ARRETER", FG);
            } else {
                button(api, 133, 140, 200, 60, PANEL, "DEMARRER", FG);
            }
            if self.hs_on {
                let mut t = Text::<24>::new();
                t.num(u32::from(self.hs_n)).str(if self.hs_n == 1 { " appareil" } else { " appareils" });
                center(api, 214, t.as_str(), FG);
                let mut d = Text::<16>::new();
                duration(&mut d, self.hs_dur);
                let mut t = Text::<32>::new();
                t.str("Duree ").str(d.as_str());
                center(api, 238, t.as_str(), FG);
                let mut s = Text::<16>::new();
                size(&mut s, self.hs_kb);
                let mut t = Text::<32>::new();
                t.str(s.as_str());
                if self.hs_limit_kb > 0 {
                    let mut l = Text::<16>::new();
                    size(&mut l, self.hs_limit_kb);
                    t.str(" / ").str(l.as_str());
                }
                center(api, 262, t.as_str(), if self.hs_alert != 0 { RED } else { FG });
                for i in 0..3 {
                    let k = self.scroll + i;
                    if k >= self.client_n {
                        break;
                    }
                    let c = &self.clients[k];
                    let mut d = Text::<16>::new();
                    duration(&mut d, c.secs);
                    let mut t = Text::<32>::new();
                    t.str(txt(&c.name[..(c.len as usize).min(14)])).str(" ").str(d.as_str());
                    center(api, 296 + 26 * i as i16, t.as_str(), DIM);
                }
            } else {
                center(api, 226, "Point d'acces coupe", DIM);
                let mut s = Text::<16>::new();
                size(&mut s, self.hs_kb);
                let mut t = Text::<32>::new();
                t.str("Derniere: ").str(s.as_str());
                if self.hs_kb > 0 {
                    center(api, 252, t.as_str(), DIM);
                }
            }
            let backend = match self.hs_backend {
                1 => "via Shizuku",
                2 => "via accessibilite",
                3 => "via root",
                _ => "aucun acces: voir app",
            };
            center(api, 384, backend, DIM);
        }
    }

    fn inside(x: i16, y: i16, rx: i16, ry: i16, w: i16, h: i16) -> bool {
        x >= rx && x < rx + w && y >= ry && y < ry + h
    }

    fn str_of(b: &[u8], n: u8) -> &str { core::str::from_utf8(&b[..(n as usize).min(b.len())]).unwrap_or("") }

    fn center(api: &Api, y: i16, s: &str, color: u16) {
        let n = s.len().min(28) as i16;
        api.text(233 - 8 * n, y, s, color);
    }

    fn button(api: &Api, x: i16, y: i16, w: u16, h: u16, fill: u16, label: &str, color: u16) {
        api.rect(x, y, w, h, fill);
        api.text(x + w as i16 / 2 - 8 * label.len() as i16, y + h as i16 / 2 - 8, label, color);
    }

    fn main(api: &'static Api) -> i32 {
        let app = unsafe { &mut *core::ptr::addr_of_mut!(APP) }.insert(new_app(api));
        api.own_back(true);
        *st!(UI) = api.lv().and_then(Ui::new);
        let blob = st!(BLOB);
        let n = api.load(blob);
        if n > 0 {
            app.index = Index::decode(&blob[..n as usize]);
        }
        app.send(HELLO, &[1]);
        app.send(LIST_REQ, &[0, 0]);
        app.send(HS_REQ, &[0]);
        app.last_hello = api.now();
        app.start_tx();
        let mut was_hs_alert = false;
        loop {
            let mut wait: i32 = if app.audio_open { 8 } else if app.recording || app.tx_id != 0 { 30 } else { 350 };
            if let Some(t) = app.vib_off {
                wait = wait.min(t.wrapping_sub(api.now()) as i32).max(0);
            }
            if let Some(e) = api.event(wait as u32) {
                match e.kind {
                    BUTTON => {
                        if st!(UI).is_some() && app.screen != Screen::Home {
                            app.go(Screen::Home);
                        } else {
                            break;
                        }
                    }
                    PAUSE => {
                        app.finish_recording();
                        if app.state != 0 {
                            app.send(CTRL, &[CTRL_STOP]);
                        }
                        app.stop_music();
                        loop {
                            match api.event(u32::MAX).map(|e| e.kind) {
                                Some(RESUME) => break,
                                Some(BUTTON) => return 0,
                                _ => {}
                            }
                        }
                        app.send(HELLO, &[1]);
                        app.send(HS_REQ, &[0]);
                        app.last_hello = api.now();
                        app.dirty = true;
                    }
                    CROWN => app.crown(e.delta),
                    LV => {
                        if let Some(act) = st!(UI).as_ref().and_then(|u| u.action(e.x as u16, e.y)) {
                            app.on_action(act);
                        }
                    }
                    TOUCH_DOWN if st!(UI).is_none() => app.touch(e.x, e.y),
                    _ => {}
                }
            }
            while let Some(m) = api.recv(st!(MSG)) {
                let m: &[u8] = m;
                let mut copy = [0u8; 128];
                copy[..m.len()].copy_from_slice(m);
                app.on_msg(&copy[..m.len()]);
            }
            if let Some(t) = app.vib_off {
                if (api.now().wrapping_sub(t) as i32) >= 0 {
                    api.vibrate(0, HZ);
                    app.vib_off = None;
                }
            }
            app.audio_step();
            app.rec_step();
            app.tx_step();
            let now = api.now();
            if !app.phone_heard && now.wrapping_sub(app.last_hello) > 2500 {
                app.send(HELLO, &[1]);
                app.send(HS_REQ, &[0]);
                app.last_hello = now;
            }
            if app.hs_busy && now.wrapping_sub(app.hs_busy_at) > 8000 {
                app.hs_busy = false;
                app.dirty = true;
            }
            let hs_poll = if app.hs_busy { 1000 } else { 3000 };
            if (app.screen == Screen::Hotspot || app.screen == Screen::Home) && now.wrapping_sub(app.hs_last_req) > hs_poll {
                app.send(HS_REQ, &[0]);
                app.hs_last_req = now;
            }
            let period = if app.recording { 250 } else { 500 };
            let tick = (app.recording || app.tx_id != 0) && now.wrapping_sub(app.last_draw) > period;
            if app.dirty || tick {
                app.draw();
            }
            was_hs_alert = app.hs_alert != 0 || was_hs_alert;
        }
        let _ = was_hs_alert;
        app_cleanup(api);
        0
    }

    fn app_cleanup(api: &Api) {
        if let Some(app) = unsafe { &mut *core::ptr::addr_of_mut!(APP) }.as_mut() {
            app.finish_recording();
            if app.state != 0 {
                app.send(CTRL, &[CTRL_STOP]);
            }
            app.reset_audio();
        }
        api.vibrate(0, HZ);
    }
}
