// Nothing / CMF OS Option A native LVGL UI (v9): zero-scroll 2x2 dashboards, dark AMOLED bordered tiles, high-contrast controls.
#![cfg(any(target_os = "none", wp2_sim))]

use crate::logic::{clock, duration, size, Text, ACT_DND, ACT_LOCK, ACT_RINGER, ACT_RING_LOUD, ACT_TORCH};
use cmf_wp2_app::lv::{Align, Batch, Class, Ev, Flag, LongMode, Lv, Obj, Prop, StockFont, ROOT};
use cmf_wp2_app::stock::{self, CIRCLE, INDICATOR, KNOB, PRESSED, WHITE};

pub const QR_SIDE: usize = 145;

// Font slots: slot 0 = stock::FONT (F32M), plus 3 helper sizes.
const F_SYS: i32 = stock::FONT as i32; // F32M
const F24: i32 = 1; // F24M
const F18: i32 = 2; // F18M
const F48: i32 = 3; // F48M

// Option A Nothing / CMF dark AMOLED palette (RGB565).
const BLACK: i32 = 0x0000;
const TILE: i32 = 0x10A3; // #16171A
const TILE_PRESS: i32 = 0x2966; // #2A2C32
const BORDER: i32 = 0x2966; // #2A2C32
const BORDER_HI: i32 = 0x3A09; // #3F424A
const TRACK: i32 = 0x2125; // #24262B
const GREY: i32 = 0x9D15; // #9CA3AF
const MUTED: i32 = 0x6B90; // #6B7280

const ACCENT: i32 = stock::ACCENT; // #FF4519 CMF orange
const GREEN: i32 = 0x1D47; // #18A838
const GREEN_BRIGHT: i32 = 0x262B; // #22C55E
const GREEN_TXT: i32 = 0x4EE0; // #4ADE80
const SPOT_ON_BG: i32 = 0x0902; // #0E2015
const SPOT_ON_BORDER: i32 = 0x1B67; // #1F6F3D

const TEL_BG: i32 = 0x10C4; // #101924
const TEL_BORDER: i32 = 0x222D; // #26466D
const TEL_TXT: i32 = 0x7DDF; // #7CB8FF

const DND_ON_BG: i32 = 0x19D1; // #1E3A8A
const DND_ON_BORDER: i32 = 0x3C1F; // #3B82F6
const DND_TXT: i32 = 0xBEDF; // #BFDBFE

const RED: i32 = 0xD8A4; // #D71921 Nothing red
const RED_BG: i32 = 0x2041; // #240B0D
const RED_TXT: i32 = 0xFACB; // #FF5A5F
const AMBER: i32 = 0xF4E1; // #F59E0B

const CLICKED: i16 = 7;

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Screen {
    Home,
    Phone,
    MusicList,
    MusicPlay,
    Rec,
    Hotspot,
    HotspotQr,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Action {
    Open(Screen),
    Back,
    RetryLink,
    PlayRow(usize),
    PrevPage,
    NextPage,
    PrevTrack,
    PlayPause,
    NextTrack,
    StopMusic,
    StartCapture,
    RecToggle,
    RecSync,
    HsToggle,
    OpenQr,
    PhoneAct(u8),
}

pub struct View<'a> {
    pub screen: Screen,
    pub phone_heard: bool,
    pub status: &'a str,
    // phone remote (#1)
    pub ph_known: bool,
    pub ph_batt: u8,
    pub ph_charging: bool,
    pub ph_temp_dc: i16,
    pub ph_torch: bool,
    pub ph_ringer: u8, // 0=silent, 1=vibrate, 2=normal
    pub ph_dnd: bool,
    pub ph_ringing: bool,
    pub ph_alert_pct: u8,
    pub ph_flags: u8,
    // music (#3)
    pub titles: &'a [&'a str; 8],
    pub list_n: u8,
    pub list_off: u16,
    pub list_total: u16,
    pub state: u8,
    pub playing: &'a str,
    pub volume: u8,
    // recorder
    pub recording: bool,
    pub rec_secs: u32,
    pub rec_level: i32,
    pub memos_n: u8,
    pub tx_active: bool,
    pub tx_pct: u8,
    // hotspot (#2)
    pub hs_known: bool,
    pub hs_on: bool,
    pub hs_busy: bool,
    pub hs_backend: u8,
    pub hs_n: u8,
    pub hs_dur: u32,
    pub hs_kb: u32,
    pub hs_limit_kb: u32,
    pub hs_alert: u8,
    pub clients: &'a [(&'a str, u32); 8],
    pub client_n: usize,
    // QR bitmap (#2)
    pub qr_state: u8,
    pub qr_rev: u16,
    pub qr_ssid: &'a str,
    pub qr_px: &'static [u16],
}

pub struct Ui {
    lv: Lv,
    b: Batch,
    cur: Option<Screen>,
    page: Obj,
    back_btn: [Obj; 2],
    // Home (Option A 2x2 tiles)
    h_link_dot: Obj,
    h_link_btn: Obj,
    h_link_lbl: Obj,
    home_tile: [Obj; 4],
    ht_tel_dot: Obj,
    ht_tel_val: Obj,
    ht_tel_bar: Obj,
    ht_spot_hdr: Obj,
    ht_spot_dot: Obj,
    ht_spot_val: Obj,
    ht_spot_sub: Obj,
    ht_mus_sub: Obj,
    ht_rec_sub: Obj,
    // Phone (Option A compact 2x2 deck)
    p_batt_val: Obj,
    p_batt_sub: Obj,
    p_torch_btn: Obj,
    p_torch_hdr: Obj,
    p_torch_val: Obj,
    p_ring_btn: Obj,
    p_ring_val: Obj,
    p_dnd_btn: Obj,
    p_dnd_hdr: Obj,
    p_dnd_val: Obj,
    p_lock_btn: Obj,
    p_lock_val: Obj,
    p_find_btn: Obj,
    p_find_lbl: Obj,
    p_alert_lbl: Obj,
    // MusicList
    m_cap_btn: Obj,
    m_empty: Obj,
    m_empty_lbl: Obj,
    m_row: [Obj; 8],
    m_row_lbl: [Obj; 8],
    m_prev_pg: Obj,
    m_next_pg: Obj,
    // MusicPlay (Option A Nothing player)
    m_vol_arc: Obj,
    m_title: Obj,
    m_prev_tr: Obj,
    m_pp_btn: Obj,
    m_pp_lbl: Obj,
    m_next_tr: Obj,
    m_vol_lbl: Obj,
    m_stop_btn: Obj,
    // Rec (Option A Nothing recorder)
    r_time: Obj,
    r_arc: Obj,
    r_btn: Obj,
    r_stop_sq: Obj,
    r_rec_dot: Obj,
    r_bar: Obj,
    r_sync_btn: Obj,
    r_sync_lbl: Obj,
    r_hint: Obj,
    // Hotspot (Option A cockpit)
    h_btn: Obj,
    h_btn_lbl: Obj,
    h_qr_btn: Obj,
    h_dur: Obj,
    h_kb: Obj,
    h_bar: Obj,
    h_hint: Obj,
    h_cli_hdr: Obj,
    h_cli_row: [Obj; 8],
    h_cli_name: [Obj; 8],
    h_cli_dur: [Obj; 8],
    // HotspotQr
    q_img: Obj,
    q_msg: Obj,
    q_ssid: Obj,
    q_drawn_rev: u16,
    q_img_ok: bool,
}

impl Ui {
    pub fn new(lv: Lv) -> Option<Self> {
        let mut b = Batch::new()?;
        for (slot, font) in [
            (stock::FONT, stock::SYSTEM_FONT),
            (F24 as u8, StockFont::F24M),
            (F18 as u8, StockFont::F18M),
            (F48 as u8, StockFont::F48M),
        ] {
            let _ = b.font(slot, font);
            let _ = b.submit(&lv);
        }
        let _ = stock::theme(&mut b);
        let _ = b.submit(&lv);

        Some(Ui {
            lv,
            b,
            cur: None,
            page: ROOT,
            back_btn: [ROOT; 2],
            h_link_dot: ROOT,
            h_link_btn: ROOT,
            h_link_lbl: ROOT,
            home_tile: [ROOT; 4],
            ht_tel_dot: ROOT,
            ht_tel_val: ROOT,
            ht_tel_bar: ROOT,
            ht_spot_hdr: ROOT,
            ht_spot_dot: ROOT,
            ht_spot_val: ROOT,
            ht_spot_sub: ROOT,
            ht_mus_sub: ROOT,
            ht_rec_sub: ROOT,
            p_batt_val: ROOT,
            p_batt_sub: ROOT,
            p_torch_btn: ROOT,
            p_torch_hdr: ROOT,
            p_torch_val: ROOT,
            p_ring_btn: ROOT,
            p_ring_val: ROOT,
            p_dnd_btn: ROOT,
            p_dnd_hdr: ROOT,
            p_dnd_val: ROOT,
            p_lock_btn: ROOT,
            p_lock_val: ROOT,
            p_find_btn: ROOT,
            p_find_lbl: ROOT,
            p_alert_lbl: ROOT,
            m_cap_btn: ROOT,
            m_empty: ROOT,
            m_empty_lbl: ROOT,
            m_row: [ROOT; 8],
            m_row_lbl: [ROOT; 8],
            m_prev_pg: ROOT,
            m_next_pg: ROOT,
            m_vol_arc: ROOT,
            m_title: ROOT,
            m_prev_tr: ROOT,
            m_pp_btn: ROOT,
            m_pp_lbl: ROOT,
            m_next_tr: ROOT,
            m_vol_lbl: ROOT,
            m_stop_btn: ROOT,
            r_time: ROOT,
            r_arc: ROOT,
            r_btn: ROOT,
            r_stop_sq: ROOT,
            r_rec_dot: ROOT,
            r_bar: ROOT,
            r_sync_btn: ROOT,
            r_sync_lbl: ROOT,
            r_hint: ROOT,
            h_btn: ROOT,
            h_btn_lbl: ROOT,
            h_qr_btn: ROOT,
            h_dur: ROOT,
            h_kb: ROOT,
            h_bar: ROOT,
            h_hint: ROOT,
            h_cli_hdr: ROOT,
            h_cli_row: [ROOT; 8],
            h_cli_name: [ROOT; 8],
            h_cli_dur: [ROOT; 8],
            q_img: ROOT,
            q_msg: ROOT,
            q_ssid: ROOT,
            q_drawn_rev: 0,
            q_img_ok: false,
        })
    }

    pub fn action(&self, h: u16, ev: i16) -> Option<Action> {
        if ev != CLICKED || h == 0 {
            return None;
        }
        if self.back_btn[0].0 == h || self.back_btn[1].0 == h {
            return Some(Action::Back);
        }
        match self.cur? {
            Screen::Home => {
                if self.home_tile[0].0 == h {
                    return Some(Action::Open(Screen::Phone));
                }
                if self.home_tile[1].0 == h {
                    return Some(Action::Open(Screen::Hotspot));
                }
                if self.home_tile[2].0 == h {
                    return Some(Action::Open(Screen::MusicList));
                }
                if self.home_tile[3].0 == h {
                    return Some(Action::Open(Screen::Rec));
                }
                if self.h_link_btn.0 == h {
                    return Some(Action::RetryLink);
                }
            }
            Screen::Phone => {
                if self.p_torch_btn.0 == h {
                    return Some(Action::PhoneAct(ACT_TORCH));
                }
                if self.p_ring_btn.0 == h {
                    return Some(Action::PhoneAct(ACT_RINGER));
                }
                if self.p_dnd_btn.0 == h {
                    return Some(Action::PhoneAct(ACT_DND));
                }
                if self.p_lock_btn.0 == h {
                    return Some(Action::PhoneAct(ACT_LOCK));
                }
                if self.p_find_btn.0 == h {
                    return Some(Action::PhoneAct(ACT_RING_LOUD));
                }
            }
            Screen::MusicList => {
                if self.m_cap_btn.0 == h {
                    return Some(Action::StartCapture);
                }
                if self.m_empty.0 == h {
                    return Some(Action::RetryLink);
                }
                for i in 0..8 {
                    if self.m_row[i].0 == h {
                        return Some(Action::PlayRow(i));
                    }
                }
                if self.m_prev_pg.0 == h {
                    return Some(Action::PrevPage);
                }
                if self.m_next_pg.0 == h {
                    return Some(Action::NextPage);
                }
            }
            Screen::MusicPlay => {
                if self.m_prev_tr.0 == h {
                    return Some(Action::PrevTrack);
                }
                if self.m_pp_btn.0 == h {
                    return Some(Action::PlayPause);
                }
                if self.m_next_tr.0 == h {
                    return Some(Action::NextTrack);
                }
                if self.m_stop_btn.0 == h {
                    return Some(Action::StopMusic);
                }
            }
            Screen::Rec => {
                if self.r_btn.0 == h {
                    return Some(Action::RecToggle);
                }
                if self.r_sync_btn.0 == h {
                    return Some(Action::RecSync);
                }
            }
            Screen::Hotspot => {
                if self.h_btn.0 == h {
                    return Some(Action::HsToggle);
                }
                if self.h_qr_btn.0 == h {
                    return Some(Action::OpenQr);
                }
            }
            Screen::HotspotQr => {}
        }
        None
    }

    fn flush_room(&mut self) {
        if self.b.bytes().len() > 1300 {
            let _ = self.b.submit(&self.lv);
        }
    }

    fn clear_screen(&mut self) {
        if self.page != ROOT {
            let _ = self.b.del(self.page);
            let _ = self.b.submit(&self.lv);
        }
        self.page = ROOT;
        self.back_btn = [ROOT; 2];
        self.h_link_dot = ROOT;
        self.h_link_btn = ROOT;
        self.h_link_lbl = ROOT;
        self.home_tile = [ROOT; 4];
        self.ht_tel_dot = ROOT;
        self.ht_tel_val = ROOT;
        self.ht_tel_bar = ROOT;
        self.ht_spot_hdr = ROOT;
        self.ht_spot_dot = ROOT;
        self.ht_spot_val = ROOT;
        self.ht_spot_sub = ROOT;
        self.ht_mus_sub = ROOT;
        self.ht_rec_sub = ROOT;
        self.p_batt_val = ROOT;
        self.p_batt_sub = ROOT;
        self.p_torch_btn = ROOT;
        self.p_torch_hdr = ROOT;
        self.p_torch_val = ROOT;
        self.p_ring_btn = ROOT;
        self.p_ring_val = ROOT;
        self.p_dnd_btn = ROOT;
        self.p_dnd_hdr = ROOT;
        self.p_dnd_val = ROOT;
        self.p_lock_btn = ROOT;
        self.p_lock_val = ROOT;
        self.p_find_btn = ROOT;
        self.p_find_lbl = ROOT;
        self.p_alert_lbl = ROOT;
        self.m_cap_btn = ROOT;
        self.m_empty = ROOT;
        self.m_empty_lbl = ROOT;
        self.m_row = [ROOT; 8];
        self.m_row_lbl = [ROOT; 8];
        self.m_prev_pg = ROOT;
        self.m_next_pg = ROOT;
        self.m_vol_arc = ROOT;
        self.m_title = ROOT;
        self.m_prev_tr = ROOT;
        self.m_pp_btn = ROOT;
        self.m_pp_lbl = ROOT;
        self.m_next_tr = ROOT;
        self.m_vol_lbl = ROOT;
        self.m_stop_btn = ROOT;
        self.r_time = ROOT;
        self.r_arc = ROOT;
        self.r_btn = ROOT;
        self.r_stop_sq = ROOT;
        self.r_rec_dot = ROOT;
        self.r_bar = ROOT;
        self.r_sync_btn = ROOT;
        self.r_sync_lbl = ROOT;
        self.r_hint = ROOT;
        self.h_btn = ROOT;
        self.h_btn_lbl = ROOT;
        self.h_qr_btn = ROOT;
        self.h_dur = ROOT;
        self.h_kb = ROOT;
        self.h_bar = ROOT;
        self.h_hint = ROOT;
        self.h_cli_hdr = ROOT;
        self.h_cli_row = [ROOT; 8];
        self.h_cli_name = [ROOT; 8];
        self.h_cli_dur = [ROOT; 8];
        self.q_img = ROOT;
        self.q_msg = ROOT;
        self.q_ssid = ROOT;
        self.q_drawn_rev = 0;
        self.q_img_ok = false;
    }

    pub fn sync(&mut self, v: &View<'_>) {
        if self.cur != Some(v.screen) {
            self.clear_screen();
            match v.screen {
                Screen::Home => self.build_home(),
                Screen::Phone => self.build_phone(),
                Screen::MusicList => self.build_music_list(),
                Screen::MusicPlay => self.build_music_play(),
                Screen::Rec => self.build_rec(),
                Screen::Hotspot => self.build_hotspot(),
                Screen::HotspotQr => self.build_hotspot_qr(),
            }
            self.cur = Some(v.screen);
            let _ = self.b.submit(&self.lv);
        }
        match v.screen {
            Screen::Home => self.update_home(v),
            Screen::Phone => self.update_phone(v),
            Screen::MusicList => self.update_music_list(v),
            Screen::MusicPlay => self.update_music_play(v),
            Screen::Rec => self.update_rec(v),
            Screen::Hotspot => self.update_hotspot(v),
            Screen::HotspotQr => self.update_hotspot_qr(v),
        }
        let _ = self.b.submit(&self.lv);
    }

    // ==================== BUILD SCREENS (OPTION A) ====================

    fn build_home(&mut self) {
        let page = panel(&mut self.b, ROOT, 466, 466, 0, BLACK, 255);
        let _ = self.b.align(page, Align::Center, 0, 0);
        self.page = page;

        // Top pill: dot + CMF HUB
        let pill = bordered_panel(&mut self.b, page, 146, 32, CIRCLE, TILE, BORDER);
        let _ = self.b.align(pill, Align::TopMid, 0, 38);
        let dot = panel(&mut self.b, pill, 8, 8, CIRCLE, ACCENT, 255);
        let _ = self.b.align(dot, Align::LeftMid, 16, 0);
        self.h_link_dot = dot;
        let lbl = label(&mut self.b, pill, "CMF HUB", F18, WHITE);
        let _ = self.b.align(lbl, Align::RightMid, -16, 0);

        // Tile 0 (Top-Left): Telephone
        let t0 = tile_btn(&mut self.b, page, 162, 142, 34, TEL_BG, TEL_BORDER);
        let _ = self.b.align(t0, Align::TopMid, -87, 92);
        let l = label(&mut self.b, t0, "TEL", F18, TEL_TXT);
        let _ = self.b.align(l, Align::TopLeft, 18, 16);
        let td = panel(&mut self.b, t0, 10, 10, CIRCLE, MUTED, 255);
        let _ = self.b.align(td, Align::TopRight, -18, 20);
        self.ht_tel_dot = td;
        let tv = label(&mut self.b, t0, "--%", F_SYS, WHITE);
        let _ = self.b.align(tv, Align::BottomLeft, 18, -32);
        self.ht_tel_val = tv;
        let tb = make_bar(&mut self.b, t0, 126, 6, TRACK, GREEN_BRIGHT);
        let _ = self.b.align(tb, Align::BottomMid, 0, -18);
        self.ht_tel_bar = tb;
        self.home_tile[0] = t0;

        // Tile 1 (Top-Right): Hotspot
        let t1 = tile_btn(&mut self.b, page, 162, 142, 34, TILE, BORDER);
        let _ = self.b.align(t1, Align::TopMid, 87, 92);
        let sh = label(&mut self.b, t1, "SPOT", F18, GREY);
        let _ = self.b.align(sh, Align::TopLeft, 18, 16);
        self.ht_spot_hdr = sh;
        let sd = panel(&mut self.b, t1, 10, 10, CIRCLE, MUTED, 255);
        let _ = self.b.align(sd, Align::TopRight, -18, 20);
        self.ht_spot_dot = sd;
        let sv = label(&mut self.b, t1, "OFF", F_SYS, GREY);
        let _ = self.b.align(sv, Align::BottomLeft, 18, -44);
        self.ht_spot_val = sv;
        let ss = label(&mut self.b, t1, "Inactif", F18, GREY);
        let _ = self.b.size(ss, 130, 22);
        let _ = self.b.long_mode(ss, LongMode::Dot);
        let _ = self.b.align(ss, Align::BottomLeft, 18, -16);
        self.ht_spot_sub = ss;
        self.home_tile[1] = t1;

        self.flush_room();

        // Tile 2 (Bottom-Left): Musique with 3 orange EQ bars
        let t2 = tile_btn(&mut self.b, page, 162, 142, 34, TILE, BORDER);
        let _ = self.b.align(t2, Align::TopMid, -87, 246);
        let b1 = panel(&mut self.b, t2, 6, 14, 3, ACCENT, 255);
        let _ = self.b.align(b1, Align::TopLeft, 18, 28);
        let b2 = panel(&mut self.b, t2, 6, 24, 3, ACCENT, 255);
        let _ = self.b.align(b2, Align::TopLeft, 29, 18);
        let b3 = panel(&mut self.b, t2, 6, 18, 3, ACCENT, 255);
        let _ = self.b.align(b3, Align::TopLeft, 40, 24);
        let ml = label(&mut self.b, t2, "Musique", F24, WHITE);
        let _ = self.b.align(ml, Align::BottomLeft, 18, -42);
        let ms = label(&mut self.b, t2, "Haut-parleur", F18, ACCENT);
        let _ = self.b.align(ms, Align::BottomLeft, 18, -16);
        self.ht_mus_sub = ms;
        self.home_tile[2] = t2;

        // Tile 3 (Bottom-Right): Micro with red REC emblem
        let t3 = tile_btn(&mut self.b, page, 162, 142, 34, TILE, BORDER);
        let _ = self.b.align(t3, Align::TopMid, 87, 246);
        let ring = bordered_panel(&mut self.b, t3, 24, 24, CIRCLE, TILE, RED);
        let _ = self.b.style(ring, Prop::BorderWidth, 0, 2);
        let _ = self.b.align(ring, Align::TopLeft, 18, 18);
        let inner = panel(&mut self.b, ring, 10, 10, CIRCLE, RED, 255);
        let _ = self.b.align(inner, Align::Center, 0, 0);
        let rl = label(&mut self.b, t3, "Micro", F24, WHITE);
        let _ = self.b.align(rl, Align::BottomLeft, 18, -42);
        let rs = label(&mut self.b, t3, "Pret · Memo", F18, GREY);
        let _ = self.b.align(rs, Align::BottomLeft, 18, -16);
        self.ht_rec_sub = rs;
        self.home_tile[3] = t3;

        // Subtle clickable bottom link status
        let lb = panel(&mut self.b, page, 220, 36, 18, BLACK, 0);
        let _ = self.b.flags(lb, &[Flag::Clickable], &[Flag::Scrollable]);
        let _ = self.b.events(lb, &[Ev::Clicked]);
        let _ = self.b.align(lb, Align::BottomMid, 0, -20);
        let ll = label(&mut self.b, lb, "Tel en attente...", F18, MUTED);
        let _ = self.b.align(ll, Align::Center, 0, 0);
        self.h_link_btn = lb;
        self.h_link_lbl = ll;
    }

    fn build_phone(&mut self) {
        let page = panel(&mut self.b, ROOT, 466, 466, 0, BLACK, 255);
        let _ = self.b.align(page, Align::Center, 0, 0);
        self.page = page;

        // Top clickable header + compact battery hero
        let hdr = panel(&mut self.b, page, 260, 82, 20, BLACK, 0);
        let _ = self.b.flags(hdr, &[Flag::Clickable], &[Flag::Scrollable]);
        let _ = self.b.events(hdr, &[Ev::Clicked]);
        let _ = self.b.align(hdr, Align::TopMid, 0, 24);
        self.back_btn[0] = hdr;

        let t = label(&mut self.b, hdr, "TELEPHONE", F18, TEL_TXT);
        let _ = self.b.align(t, Align::TopMid, 0, 2);
        let bv = label(&mut self.b, hdr, "--%", F_SYS, WHITE);
        let _ = self.b.align(bv, Align::TopMid, 0, 24);
        self.p_batt_val = bv;
        let bs = label(&mut self.b, hdr, "En attente...", F18, GREY);
        let _ = self.b.align(bs, Align::BottomMid, 0, 0);
        self.p_batt_sub = bs;

        // 2x2 Quick Controls Grid (166x108 tiles, zero scroll!)
        let t0 = tile_btn(&mut self.b, page, 166, 108, 28, TILE, BORDER);
        let _ = self.b.align(t0, Align::TopMid, -88, 116);
        let th = label(&mut self.b, t0, "TORCHE", F18, GREY);
        let _ = self.b.align(th, Align::TopLeft, 16, 14);
        let tv = label(&mut self.b, t0, "OFF", F_SYS, WHITE);
        let _ = self.b.align(tv, Align::BottomLeft, 16, -14);
        self.p_torch_btn = t0;
        self.p_torch_hdr = th;
        self.p_torch_val = tv;

        let t1 = tile_btn(&mut self.b, page, 166, 108, 28, TILE, BORDER);
        let _ = self.b.align(t1, Align::TopMid, 88, 116);
        let l = label(&mut self.b, t1, "SONNERIE", F18, GREY);
        let _ = self.b.align(l, Align::TopLeft, 16, 14);
        let rv = label(&mut self.b, t1, "SON", F_SYS, WHITE);
        let _ = self.b.align(rv, Align::BottomLeft, 16, -14);
        self.p_ring_btn = t1;
        self.p_ring_val = rv;

        self.flush_room();

        let t2 = tile_btn(&mut self.b, page, 166, 108, 28, TILE, BORDER);
        let _ = self.b.align(t2, Align::TopMid, -88, 234);
        let dh = label(&mut self.b, t2, "DND", F18, GREY);
        let _ = self.b.align(dh, Align::TopLeft, 16, 14);
        let dv = label(&mut self.b, t2, "OFF", F_SYS, WHITE);
        let _ = self.b.align(dv, Align::BottomLeft, 16, -14);
        self.p_dnd_btn = t2;
        self.p_dnd_hdr = dh;
        self.p_dnd_val = dv;

        let t3 = tile_btn(&mut self.b, page, 166, 108, 28, TILE, BORDER);
        let _ = self.b.align(t3, Align::TopMid, 88, 234);
        let l = label(&mut self.b, t3, "ECRAN", F18, GREY);
        let _ = self.b.align(l, Align::TopLeft, 16, 14);
        let lv = label(&mut self.b, t3, "LOCK", F24, WHITE);
        let _ = self.b.align(lv, Align::BottomLeft, 16, -16);
        self.p_lock_btn = t3;
        self.p_lock_val = lv;

        // Bottom Find My Phone pill
        let fb = tile_btn(&mut self.b, page, 292, 64, CIRCLE, RED_BG, RED);
        let _ = self.b.style(fb, Prop::BorderWidth, 0, 2);
        let _ = self.b.align(fb, Align::BottomMid, 0, -44);
        let fl = label(&mut self.b, fb, "FAIRE SONNER", F24, WHITE);
        let _ = self.b.align(fl, Align::Center, 0, 0);
        self.p_find_btn = fb;
        self.p_find_lbl = fl;

        let al = label(&mut self.b, page, "", F18, MUTED);
        let _ = self.b.align(al, Align::BottomMid, 0, -16);
        self.p_alert_lbl = al;
    }

    fn build_hotspot(&mut self) {
        let Ok((page, _bar)) = stock::page(&mut self.b) else { return };
        self.page = page;
        let _ = self.b.style(page, Prop::PadTop, 0, 44);
        let _ = self.b.style(page, Prop::PadRow, 0, 12);

        let t = label(&mut self.b, page, "POINT D'ACCES", F18, ACCENT);
        let _ = self.b.size(t, 352, 28);
        let _ = self.b.style(t, Prop::TextAlign, 0, 2);
        let _ = self.b.flags(t, &[Flag::Clickable], &[]);
        let _ = self.b.events(t, &[Ev::Clicked]);
        self.back_btn[0] = t;

        // Top row: main toggle pill (248x86) + square QR tile (94x86) side by side
        let row1 = panel(&mut self.b, page, 352, 86, 0, BLACK, 0);
        let btn = tile_btn(&mut self.b, row1, 248, 86, CIRCLE, ACCENT, ACCENT);
        let _ = self.b.style(btn, Prop::BorderWidth, 0, 0);
        let _ = self.b.align(btn, Align::LeftMid, 0, 0);
        let blbl = label(&mut self.b, btn, "LANCER", F_SYS, WHITE);
        let _ = self.b.align(blbl, Align::Center, 0, 0);
        self.h_btn = btn;
        self.h_btn_lbl = blbl;

        let qbtn = tile_btn(&mut self.b, row1, 94, 86, 28, TILE, BORDER_HI);
        let _ = self.b.align(qbtn, Align::RightMid, 0, 0);
        // Geometric 2x2 mini QR motif
        let q1 = panel(&mut self.b, qbtn, 8, 8, 1, WHITE, 255);
        let _ = self.b.align(q1, Align::TopMid, -6, 18);
        let q2 = bordered_panel(&mut self.b, qbtn, 8, 8, 1, TILE, WHITE);
        let _ = self.b.align(q2, Align::TopMid, 6, 18);
        let q3 = bordered_panel(&mut self.b, qbtn, 8, 8, 1, TILE, WHITE);
        let _ = self.b.align(q3, Align::TopMid, -6, 30);
        let q4 = panel(&mut self.b, qbtn, 8, 8, 1, ACCENT, 255);
        let _ = self.b.align(q4, Align::TopMid, 6, 30);
        let ql = label(&mut self.b, qbtn, "QR", F18, WHITE);
        let _ = self.b.align(ql, Align::BottomMid, 0, -14);
        self.h_qr_btn = qbtn;

        self.flush_room();

        // 2 Stat Tiles side by side (171x102 each)
        let row2 = panel(&mut self.b, page, 352, 102, 0, BLACK, 0);
        let c1 = bordered_panel(&mut self.b, row2, 171, 102, 28, TILE, BORDER);
        let _ = self.b.align(c1, Align::LeftMid, 0, 0);
        let l1 = label(&mut self.b, c1, "DUREE", F18, GREY);
        let _ = self.b.align(l1, Align::TopLeft, 16, 14);
        let dv = label(&mut self.b, c1, "--", F_SYS, WHITE);
        let _ = self.b.align(dv, Align::BottomLeft, 16, -14);
        self.h_dur = dv;

        let c2 = bordered_panel(&mut self.b, row2, 171, 102, 28, TILE, BORDER);
        let _ = self.b.align(c2, Align::RightMid, 0, 0);
        let l2 = label(&mut self.b, c2, "PARTAGE", F18, GREY);
        let _ = self.b.align(l2, Align::TopLeft, 16, 14);
        let kv = label(&mut self.b, c2, "--", F_SYS, ACCENT);
        let _ = self.b.align(kv, Align::BottomLeft, 16, -14);
        self.h_kb = kv;

        let bar = make_bar(&mut self.b, page, 320, 6, TRACK, ACCENT);
        self.h_bar = bar;

        let hint = label(&mut self.b, page, "", F18, MUTED);
        let _ = self.b.size(hint, 352, 26);
        let _ = self.b.style(hint, Prop::TextAlign, 0, 2);
        self.h_hint = hint;

        let ch = label(&mut self.b, page, "APPAREILS (0)", F18, GREY);
        let _ = self.b.size(ch, 352, 24);
        let _ = self.b.style(ch, Prop::TextAlign, 0, 2);
        self.h_cli_hdr = ch;

        for i in 0..8 {
            self.flush_room();
            let c = bordered_panel(&mut self.b, page, 352, 74, 24, TILE, BORDER);
            let dot = panel(&mut self.b, c, 10, 10, CIRCLE, GREEN_BRIGHT, 255);
            let _ = self.b.align(dot, Align::LeftMid, 20, 0);
            let n = label(&mut self.b, c, "", F24, WHITE);
            let _ = self.b.size(n, 224, 30);
            let _ = self.b.long_mode(n, LongMode::Dot);
            let _ = self.b.align(n, Align::LeftMid, 42, 0);
            let d = label(&mut self.b, c, "", F18, ACCENT);
            let _ = self.b.align(d, Align::RightMid, -20, 0);
            self.h_cli_row[i] = c;
            self.h_cli_name[i] = n;
            self.h_cli_dur[i] = d;
        }

        self.flush_room();
        let bk = tile_btn(&mut self.b, page, 180, 52, CIRCLE, TILE, BORDER);
        let bl = label(&mut self.b, bk, "Retour", F24, GREY);
        let _ = self.b.align(bl, Align::Center, 0, 0);
        self.back_btn[1] = bk;
    }

    fn build_hotspot_qr(&mut self) {
        let page = panel(&mut self.b, ROOT, 466, 466, 0, BLACK, 255);
        let _ = self.b.align(page, Align::Center, 0, 0);
        self.page = page;

        let t = label(&mut self.b, page, "QR WI-FI", F18, ACCENT);
        let _ = self.b.align(t, Align::TopMid, 0, 38);
        let _ = self.b.flags(t, &[Flag::Clickable], &[]);
        let _ = self.b.events(t, &[Ev::Clicked]);
        self.back_btn[0] = t;

        let box_w = bordered_panel(&mut self.b, page, 232, 232, 28, WHITE, BORDER);
        let _ = self.b.align(box_w, Align::Center, 0, -4);

        let _ = self.b.submit(&self.lv);
        if let Ok(img) = self.b.image(box_w) {
            let _ = self.b.align(img, Align::Center, 0, 0);
            if self.b.submit(&self.lv).is_ok() {
                self.q_img = img;
                self.q_img_ok = true;
            }
        }

        let msg = label(&mut self.b, box_w, "Chargement...", F18, BLACK);
        let _ = self.b.size(msg, 204, 120);
        let _ = self.b.style(msg, Prop::TextAlign, 0, 2);
        let _ = self.b.align(msg, Align::Center, 0, 0);
        self.q_msg = msg;

        let ssid = label(&mut self.b, page, "", F24, WHITE);
        let _ = self.b.size(ssid, 340, 34);
        let _ = self.b.style(ssid, Prop::TextAlign, 0, 2);
        let _ = self.b.long_mode(ssid, LongMode::Dot);
        let _ = self.b.align(ssid, Align::BottomMid, 0, -68);
        self.q_ssid = ssid;

        let bk = tile_btn(&mut self.b, page, 150, 42, CIRCLE, TILE, BORDER);
        let _ = self.b.align(bk, Align::BottomMid, 0, -16);
        let bl = label(&mut self.b, bk, "Retour", F18, GREY);
        let _ = self.b.align(bl, Align::Center, 0, 0);
        self.back_btn[1] = bk;
    }

    fn build_music_list(&mut self) {
        let Ok((page, _bar)) = stock::page(&mut self.b) else { return };
        self.page = page;
        let _ = self.b.style(page, Prop::PadTop, 0, 44);
        let _ = self.b.style(page, Prop::PadRow, 0, 10);

        let t = label(&mut self.b, page, "MUSIQUE", F18, ACCENT);
        let _ = self.b.size(t, 352, 28);
        let _ = self.b.style(t, Prop::TextAlign, 0, 2);
        let _ = self.b.flags(t, &[Flag::Clickable], &[]);
        let _ = self.b.events(t, &[Ev::Clicked]);
        self.back_btn[0] = t;

        let cap = tile_btn(&mut self.b, page, 352, 76, CIRCLE, ACCENT, ACCENT);
        let _ = self.b.style(cap, Prop::BorderWidth, 0, 0);
        let cl = label(&mut self.b, cap, "Son du telephone", F24, WHITE);
        let _ = self.b.align(cl, Align::Center, 0, 0);
        self.m_cap_btn = cap;

        let empty = tile_btn(&mut self.b, page, 352, 104, 28, TILE, BORDER);
        let elbl = label(&mut self.b, empty, "Aucune musique", F18, GREY);
        let _ = self.b.style(elbl, Prop::TextAlign, 0, 2);
        let _ = self.b.align(elbl, Align::Center, 0, 0);
        self.m_empty = empty;
        self.m_empty_lbl = elbl;

        for i in 0..8 {
            self.flush_room();
            let c = tile_btn(&mut self.b, page, 352, 76, 24, TILE, BORDER);
            let dot = panel(&mut self.b, c, 10, 10, CIRCLE, ACCENT, 255);
            let _ = self.b.align(dot, Align::LeftMid, 22, 0);
            let l = label(&mut self.b, c, "", F24, WHITE);
            let _ = self.b.size(l, 290, 32);
            let _ = self.b.long_mode(l, LongMode::Dot);
            let _ = self.b.align(l, Align::LeftMid, 44, 0);
            self.m_row[i] = c;
            self.m_row_lbl[i] = l;
        }

        self.flush_room();
        let pbtn = tile_btn(&mut self.b, page, 260, 56, CIRCLE, TILE, BORDER);
        let pl = label(&mut self.b, pbtn, "Page precedente", F18, WHITE);
        let _ = self.b.align(pl, Align::Center, 0, 0);
        self.m_prev_pg = pbtn;

        let nbtn = tile_btn(&mut self.b, page, 260, 56, CIRCLE, TILE, BORDER);
        let nl = label(&mut self.b, nbtn, "Page suivante", F18, WHITE);
        let _ = self.b.align(nl, Align::Center, 0, 0);
        self.m_next_pg = nbtn;

        let bk = tile_btn(&mut self.b, page, 180, 52, CIRCLE, TILE, BORDER);
        let bl = label(&mut self.b, bk, "Retour", F24, GREY);
        let _ = self.b.align(bl, Align::Center, 0, 0);
        self.back_btn[1] = bk;
    }

    fn build_music_play(&mut self) {
        let page = panel(&mut self.b, ROOT, 466, 466, 0, BLACK, 255);
        let _ = self.b.align(page, Align::Center, 0, 0);
        self.page = page;

        // Thin bezel volume arc (Nothing style)
        let arc = self.b.create(Class::Arc, page).unwrap_or(ROOT);
        let _ = self.b.size(arc, 446, 446);
        let _ = self.b.align(arc, Align::Center, 0, 0);
        let _ = self.b.angles(arc, 135, 45, 0);
        let _ = self.b.style(arc, Prop::ArcWidth, 0, 7);
        let _ = self.b.style(arc, Prop::ArcWidth, INDICATOR, 7);
        let _ = self.b.style(arc, Prop::ArcRounded, 0, 1);
        let _ = self.b.style(arc, Prop::ArcRounded, INDICATOR, 1);
        let _ = self.b.style(arc, Prop::ArcColor, 0, TRACK);
        let _ = self.b.style(arc, Prop::ArcColor, INDICATOR, ACCENT);
        let _ = self.b.style(arc, Prop::BgOpa, KNOB, 0);
        let _ = self.b.style(arc, Prop::Opa, KNOB, 0);
        let _ = self.b.flags(arc, &[], &[Flag::Clickable, Flag::Scrollable]);
        self.m_vol_arc = arc;

        let badge = bordered_panel(&mut self.b, page, 168, 28, CIRCLE, TILE, BORDER);
        let _ = self.b.align(badge, Align::TopMid, 0, 54);
        let bl = label(&mut self.b, badge, "HAUT-PARLEUR", F18, ACCENT);
        let _ = self.b.align(bl, Align::Center, 0, 0);

        let title = label(&mut self.b, page, "", F_SYS, WHITE);
        let _ = self.b.size(title, 330, 42);
        let _ = self.b.style(title, Prop::TextAlign, 0, 2);
        let _ = self.b.long_mode(title, LongMode::ScrollCircular);
        let _ = self.b.align(title, Align::TopMid, 0, 94);
        self.m_title = title;

        let prev = tile_btn(&mut self.b, page, 84, 84, CIRCLE, TILE, BORDER);
        let _ = self.b.align(prev, Align::Center, -124, 6);
        let l = label(&mut self.b, prev, "<<", F24, WHITE);
        let _ = self.b.align(l, Align::Center, 0, 0);
        self.m_prev_tr = prev;

        // Nothing high-contrast pure WHITE central Play/Pause circle with BLACK icon
        let pp = tile_btn(&mut self.b, page, 130, 130, CIRCLE, WHITE, WHITE);
        let _ = self.b.style(pp, Prop::BorderWidth, 0, 0);
        let _ = self.b.align(pp, Align::Center, 0, 6);
        let ppl = label(&mut self.b, pp, "||", F_SYS, BLACK);
        let _ = self.b.align(ppl, Align::Center, 0, 0);
        self.m_pp_btn = pp;
        self.m_pp_lbl = ppl;

        let next = tile_btn(&mut self.b, page, 84, 84, CIRCLE, TILE, BORDER);
        let _ = self.b.align(next, Align::Center, 124, 6);
        let l = label(&mut self.b, next, ">>", F24, WHITE);
        let _ = self.b.align(l, Align::Center, 0, 0);
        self.m_next_tr = next;

        let vl = label(&mut self.b, page, "VOL 55% · MOLETTE", F18, GREY);
        let _ = self.b.align(vl, Align::BottomMid, 0, -96);
        self.m_vol_lbl = vl;

        let stop = tile_btn(&mut self.b, page, 180, 48, CIRCLE, RED_BG, RED);
        let _ = self.b.align(stop, Align::BottomMid, 0, -34);
        let sl = label(&mut self.b, stop, "ARRETER", F18, RED_TXT);
        let _ = self.b.align(sl, Align::Center, 0, 0);
        self.m_stop_btn = stop;
    }

    fn build_rec(&mut self) {
        let page = panel(&mut self.b, ROOT, 466, 466, 0, BLACK, 255);
        let _ = self.b.align(page, Align::Center, 0, 0);
        self.page = page;

        let t = label(&mut self.b, page, "DICTAPHONE", F18, RED);
        let _ = self.b.align(t, Align::TopMid, 0, 36);
        let _ = self.b.flags(t, &[Flag::Clickable], &[]);
        let _ = self.b.events(t, &[Ev::Clicked]);
        self.back_btn[0] = t;

        let tm = label(&mut self.b, page, "0:00", F48, GREY);
        let _ = self.b.align(tm, Align::TopMid, 0, 68);
        self.r_time = tm;

        let arc = self.b.create(Class::Arc, page).unwrap_or(ROOT);
        let _ = self.b.size(arc, 214, 214);
        let _ = self.b.align(arc, Align::Center, 0, 16);
        let _ = self.b.angles(arc, 0, 360, 270);
        let _ = self.b.style(arc, Prop::ArcWidth, 0, 8);
        let _ = self.b.style(arc, Prop::ArcWidth, INDICATOR, 8);
        let _ = self.b.style(arc, Prop::ArcRounded, 0, 1);
        let _ = self.b.style(arc, Prop::ArcRounded, INDICATOR, 1);
        let _ = self.b.style(arc, Prop::ArcColor, 0, TRACK);
        let _ = self.b.style(arc, Prop::ArcColor, INDICATOR, RED);
        let _ = self.b.style(arc, Prop::BgOpa, KNOB, 0);
        let _ = self.b.style(arc, Prop::Opa, KNOB, 0);
        let _ = self.b.flags(arc, &[], &[Flag::Clickable, Flag::Scrollable]);
        self.r_arc = arc;

        // Nothing Recorder button: white rounded square when recording, red circle when idle
        let btn = tile_btn(&mut self.b, page, 160, 160, CIRCLE, TILE, RED);
        let _ = self.b.style(btn, Prop::BorderWidth, 0, 3);
        let _ = self.b.align(btn, Align::Center, 0, 16);
        let sq = panel(&mut self.b, btn, 44, 44, 10, WHITE, 255);
        let _ = self.b.align(sq, Align::Center, 0, 0);
        let rd = panel(&mut self.b, btn, 52, 52, CIRCLE, RED, 255);
        let _ = self.b.align(rd, Align::Center, 0, 0);
        self.r_btn = btn;
        self.r_stop_sq = sq;
        self.r_rec_dot = rd;

        let bar = make_bar(&mut self.b, page, 220, 8, TRACK, ACCENT);
        let _ = self.b.align(bar, Align::BottomMid, 0, -68);
        self.r_bar = bar;

        let sync = tile_btn(&mut self.b, page, 210, 48, CIRCLE, TILE, ACCENT);
        let _ = self.b.align(sync, Align::BottomMid, 0, -24);
        let sl = label(&mut self.b, sync, "Envoyer", F18, ACCENT);
        let _ = self.b.align(sl, Align::Center, 0, 0);
        self.r_sync_btn = sync;
        self.r_sync_lbl = sl;

        let hint = label(&mut self.b, page, "Appuyer pour enregistrer", F18, GREY);
        let _ = self.b.align(hint, Align::BottomMid, 0, -32);
        self.r_hint = hint;
    }

    // ==================== UPDATE IN PLACE ====================

    fn update_home(&mut self, v: &View<'_>) {
        // Link pill dot + bottom caption
        let _ = self.b.style(self.h_link_dot, Prop::BgColor, 0, if v.phone_heard { GREEN_BRIGHT } else { ACCENT });
        let _ = self.b.text(self.h_link_lbl, if v.phone_heard { "Tel connecte" } else { "Ouvrir CMF Hub" });
        let _ = self.b.style(self.h_link_lbl, Prop::TextColor, 0, if v.phone_heard { MUTED } else { ACCENT });

        // Tile 0: Telephone
        let mut tv = Text::<12>::new();
        if v.ph_known {
            tv.num(u32::from(v.ph_batt));
            tv.str("%");
        } else {
            tv.str("--%");
        }
        let _ = self.b.text(self.ht_tel_val, tv.as_str());
        let batt_col = if v.ph_charging { GREEN_BRIGHT } else if v.ph_known && v.ph_batt <= 15 { RED } else { TEL_TXT };
        let _ = self.b.style(self.ht_tel_dot, Prop::BgColor, 0, if v.ph_known { batt_col } else { MUTED });
        let _ = self.b.value(self.ht_tel_bar, if v.ph_known { i32::from(v.ph_batt.min(100)) } else { 0 }, false);
        let _ = self.b.style(self.ht_tel_bar, Prop::BgColor, INDICATOR, batt_col);

        // Tile 1: Hotspot
        let on = v.hs_known && v.hs_on;
        let _ = self.b.style(self.home_tile[1], Prop::BgColor, 0, if on { SPOT_ON_BG } else { TILE });
        let _ = self.b.style(self.home_tile[1], Prop::BorderColor, 0, if on { SPOT_ON_BORDER } else { BORDER });
        let _ = self.b.style(self.ht_spot_hdr, Prop::TextColor, 0, if on { GREEN_TXT } else { GREY });
        let _ = self.b.style(self.ht_spot_dot, Prop::BgColor, 0, if on { GREEN_BRIGHT } else { MUTED });
        let _ = self.b.text(self.ht_spot_val, if !v.hs_known { "--" } else if on { "ON" } else { "OFF" });
        let _ = self.b.style(self.ht_spot_val, Prop::TextColor, 0, if on { GREEN_TXT } else { GREY });
        let mut sub = Text::<16>::new();
        if on {
            size(&mut sub, v.hs_kb);
        } else {
            sub.str("Inactif");
        }
        let _ = self.b.text(self.ht_spot_sub, sub.as_str());

        // Tile 2: Musique
        let mtxt = if v.state == 1 { "En cours" } else if v.state == 2 { "Pause" } else { "Haut-parleur" };
        let _ = self.b.text(self.ht_mus_sub, mtxt);

        // Tile 3: Micro
        let mut rtxt = Text::<16>::new();
        if v.recording {
            rtxt.str("REC...");
        } else if v.memos_n > 0 {
            rtxt.num(u32::from(v.memos_n));
            rtxt.str(" memo(s)");
        } else {
            rtxt.str("Pret · Memo");
        }
        let _ = self.b.text(self.ht_rec_sub, rtxt.as_str());
    }

    fn update_phone(&mut self, v: &View<'_>) {
        if !v.ph_known {
            let _ = self.b.text(self.p_batt_val, "--%");
            let _ = self.b.text(self.p_batt_sub, "Tel non connecte");
            let _ = self.b.text(self.p_alert_lbl, "");
            return;
        }
        let mut bv = Text::<12>::new();
        bv.num(u32::from(v.ph_batt));
        bv.str("%");
        let _ = self.b.text(self.p_batt_val, bv.as_str());
        let bcol = if v.ph_charging { GREEN_BRIGHT } else if v.ph_batt <= 15 { RED } else { WHITE };
        let _ = self.b.style(self.p_batt_val, Prop::TextColor, 0, bcol);

        let mut sub = Text::<28>::new();
        if v.ph_temp_dc > 0 {
            sub.num((v.ph_temp_dc / 10) as u32);
            sub.str(" C · ");
        }
        sub.str(if v.ph_charging { "Charge" } else { "Batterie" });
        let _ = self.b.text(self.p_batt_sub, sub.as_str());

        // Torche tile
        let _ = self.b.style(self.p_torch_btn, Prop::BgColor, 0, if v.ph_torch { ACCENT } else { TILE });
        let _ = self.b.style(self.p_torch_btn, Prop::BorderColor, 0, if v.ph_torch { ACCENT } else { BORDER });
        let _ = self.b.style(self.p_torch_hdr, Prop::TextColor, 0, if v.ph_torch { WHITE } else { GREY });
        let _ = self.b.text(self.p_torch_val, if v.ph_torch { "ON" } else { "OFF" });

        // Sonnerie tile
        let (rtxt, rcol) = match v.ph_ringer {
            0 => ("MUET", RED),
            1 => ("VIBR", AMBER),
            _ => ("SON", WHITE),
        };
        let _ = self.b.text(self.p_ring_val, rtxt);
        let _ = self.b.style(self.p_ring_val, Prop::TextColor, 0, rcol);

        // DND tile
        let _ = self.b.style(self.p_dnd_btn, Prop::BgColor, 0, if v.ph_dnd { DND_ON_BG } else { TILE });
        let _ = self.b.style(self.p_dnd_btn, Prop::BorderColor, 0, if v.ph_dnd { DND_ON_BORDER } else { BORDER });
        let _ = self.b.style(self.p_dnd_hdr, Prop::TextColor, 0, if v.ph_dnd { DND_TXT } else { GREY });
        let _ = self.b.text(self.p_dnd_val, if v.ph_dnd { "ON" } else { "OFF" });

        // Lock tile
        let has_shiz = (v.ph_flags & 1) != 0;
        let _ = self.b.text(self.p_lock_val, if has_shiz { "LOCK" } else { "Shizuku" });
        let _ = self.b.style(self.p_lock_val, Prop::TextColor, 0, if has_shiz { WHITE } else { MUTED });

        // Find My Phone pill
        let _ = self.b.style(self.p_find_btn, Prop::BgColor, 0, if v.ph_ringing { RED } else { RED_BG });
        let _ = self.b.text(self.p_find_lbl, if v.ph_ringing { "STOP SONNERIE" } else { "FAIRE SONNER" });

        // Charge alert footer
        let mut al = Text::<24>::new();
        if v.ph_alert_pct > 0 {
            al.str("Alerte charge : ");
            al.num(u32::from(v.ph_alert_pct));
            al.str("%");
        }
        let _ = self.b.text(self.p_alert_lbl, al.as_str());
    }

    fn update_hotspot(&mut self, v: &View<'_>) {
        if !v.phone_heard || !v.hs_known {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, TILE);
            let _ = self.b.text(self.h_btn_lbl, "ATTENTE");
            let _ = self.b.text(self.h_dur, "--");
            let _ = self.b.text(self.h_kb, "--");
            set_visible(&mut self.b, self.h_bar, false);
            let _ = self.b.text(self.h_hint, "Ouvre CMF Hub sur le tel");
            let _ = self.b.text(self.h_cli_hdr, "APPAREILS (0)");
            for i in 0..8 {
                set_visible(&mut self.b, self.h_cli_row[i], false);
            }
            return;
        }

        if v.hs_busy {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, TILE_PRESS);
            let _ = self.b.text(self.h_btn_lbl, if v.hs_on { "ARRET..." } else { "LANCE..." });
        } else if v.hs_alert != 0 {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, RED);
            let _ = self.b.text(self.h_btn_lbl, "SEUIL");
        } else if v.hs_on {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, GREEN);
            let _ = self.b.text(self.h_btn_lbl, "COUPER");
        } else {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, ACCENT);
            let _ = self.b.text(self.h_btn_lbl, "LANCER");
        }

        if v.hs_on {
            let mut d = Text::<16>::new();
            duration(&mut d, v.hs_dur);
            let _ = self.b.text(self.h_dur, d.as_str());
            let mut k = Text::<16>::new();
            size(&mut k, v.hs_kb);
            let _ = self.b.text(self.h_kb, k.as_str());
        } else {
            let _ = self.b.text(self.h_dur, "0s");
            let _ = self.b.text(self.h_kb, "0 Mo");
        }

        let show_bar = v.hs_on && v.hs_limit_kb > 0;
        set_visible(&mut self.b, self.h_bar, show_bar);
        if show_bar {
            let pct = ((v.hs_kb * 100) / v.hs_limit_kb).min(100) as i32;
            let _ = self.b.value(self.h_bar, pct, false);
            let _ = self.b.style(self.h_bar, Prop::BgColor, INDICATOR, if v.hs_alert != 0 { RED } else { ACCENT });
        }

        let hint = match v.hs_backend {
            1 => "Shizuku · Veille OK",
            2 => "Param. systeme · Veille OK",
            _ => "Autorisez Shizuku dans CMF Hub",
        };
        let _ = self.b.text(self.h_hint, hint);

        let mut hdr = Text::<24>::new();
        hdr.str("APPAREILS (");
        hdr.num(u32::from(v.hs_n));
        hdr.str(")");
        let _ = self.b.text(self.h_cli_hdr, hdr.as_str());

        for i in 0..8 {
            let show = v.hs_on && i < v.client_n;
            set_visible(&mut self.b, self.h_cli_row[i], show);
            if show {
                let (name, secs) = v.clients[i];
                let _ = self.b.text(self.h_cli_name[i], name);
                let mut cd = Text::<16>::new();
                duration(&mut cd, secs);
                let _ = self.b.text(self.h_cli_dur[i], cd.as_str());
            }
        }
    }

    fn update_hotspot_qr(&mut self, v: &View<'_>) {
        let _ = self.b.text(self.q_ssid, v.qr_ssid);
        if v.qr_state == 1 && self.q_img_ok {
            set_visible(&mut self.b, self.q_msg, false);
            set_visible(&mut self.b, self.q_img, true);
            if self.q_drawn_rev != v.qr_rev {
                let _ = self.b.set_image(self.q_img, v.qr_px, QR_SIDE as u16, QR_SIDE as u16);
                self.q_drawn_rev = v.qr_rev;
            }
        } else {
            if self.q_img_ok {
                set_visible(&mut self.b, self.q_img, false);
            }
            set_visible(&mut self.b, self.q_msg, true);
            let txt = if v.qr_state == 2 {
                "Saisissez SSID\net mot de passe\ndans CMF Hub"
            } else if v.qr_state == 1 && !self.q_img_ok {
                "Loader ancien\n(maj loader FMC)"
            } else {
                "Chargement QR..."
            };
            let _ = self.b.text(self.q_msg, txt);
        }
    }

    fn update_music_list(&mut self, v: &View<'_>) {
        let empty = v.list_n == 0;
        set_visible(&mut self.b, self.m_empty, empty);
        if empty {
            let msg = if !v.phone_heard {
                "Tel non connecte\nOuvre CMF Hub"
            } else {
                "Aucun fichier local\n(ou Son du telephone)"
            };
            let _ = self.b.text(self.m_empty_lbl, msg);
        }
        for i in 0..8 {
            let show = i < v.list_n as usize;
            set_visible(&mut self.b, self.m_row[i], show);
            if show {
                let _ = self.b.text(self.m_row_lbl[i], v.titles[i]);
            }
        }
        set_visible(&mut self.b, self.m_prev_pg, v.list_off >= 8);
        set_visible(&mut self.b, self.m_next_pg, v.list_off + 8 < v.list_total);
    }

    fn update_music_play(&mut self, v: &View<'_>) {
        let _ = self.b.value(self.m_vol_arc, i32::from(v.volume), false);
        let _ = self.b.text(self.m_title, if v.playing.is_empty() { "Musique" } else { v.playing });
        let _ = self.b.text(self.m_pp_lbl, if v.state == 2 { ">" } else { "||" });
        let mut vol = Text::<24>::new();
        vol.str("VOL ");
        vol.num(u32::from(v.volume));
        vol.str("% · MOLETTE");
        let _ = self.b.text(self.m_vol_lbl, vol.as_str());
    }

    fn update_rec(&mut self, v: &View<'_>) {
        let mut t = Text::<16>::new();
        clock(&mut t, if v.recording { v.rec_secs } else { 0 });
        let _ = self.b.text(self.r_time, t.as_str());
        let _ = self.b.style(self.r_time, Prop::TextColor, 0, if v.recording { WHITE } else { GREY });

        let lvl = if v.recording { ((v.rec_level * 100) / 8000).clamp(6, 100) } else { 0 };
        let _ = self.b.value(self.r_arc, lvl, false);

        if v.recording {
            let _ = self.b.style(self.r_btn, Prop::BgColor, 0, RED);
            let _ = self.b.style(self.r_btn, Prop::BorderWidth, 0, 0);
            set_visible(&mut self.b, self.r_stop_sq, true);
            set_visible(&mut self.b, self.r_rec_dot, false);
        } else {
            let _ = self.b.style(self.r_btn, Prop::BgColor, 0, TILE);
            let _ = self.b.style(self.r_btn, Prop::BorderWidth, 0, 3);
            set_visible(&mut self.b, self.r_stop_sq, false);
            set_visible(&mut self.b, self.r_rec_dot, true);
        }

        set_visible(&mut self.b, self.r_bar, v.tx_active);
        if v.tx_active {
            let _ = self.b.value(self.r_bar, i32::from(v.tx_pct), false);
            set_visible(&mut self.b, self.r_sync_btn, false);
            set_visible(&mut self.b, self.r_hint, true);
            let mut s = Text::<24>::new();
            s.str("Envoi ");
            s.num(u32::from(v.tx_pct));
            s.str("%");
            let _ = self.b.text(self.r_hint, s.as_str());
        } else if !v.recording && v.memos_n > 0 {
            set_visible(&mut self.b, self.r_sync_btn, true);
            set_visible(&mut self.b, self.r_hint, false);
            let mut s = Text::<24>::new();
            s.str("Envoyer (");
            s.num(u32::from(v.memos_n));
            s.str(")");
            let _ = self.b.text(self.r_sync_lbl, s.as_str());
        } else {
            set_visible(&mut self.b, self.r_sync_btn, false);
            set_visible(&mut self.b, self.r_hint, true);
            let msg = if !v.status.is_empty() {
                v.status
            } else if v.recording {
                "Enregistrement · Envoi auto"
            } else {
                "Appuyer pour enregistrer"
            };
            let _ = self.b.text(self.r_hint, msg);
        }
    }
}

// ==================== OPTION A WIDGET HELPERS ====================

fn set_visible(b: &mut Batch, obj: Obj, show: bool) {
    if obj == ROOT {
        return;
    }
    if show {
        let _ = b.flags(obj, &[], &[Flag::Hidden]);
    } else {
        let _ = b.flags(obj, &[Flag::Hidden], &[]);
    }
}

fn panel(b: &mut Batch, parent: Obj, w: i32, h: i32, radius: i32, bg: i32, opa: i32) -> Obj {
    let o = b.create(Class::Obj, parent).unwrap_or(ROOT);
    let _ = b.size(o, w, h);
    for p in [Prop::PadTop, Prop::PadBottom, Prop::PadLeft, Prop::PadRight, Prop::BorderWidth] {
        let _ = b.style(o, p, 0, 0);
    }
    let _ = b.style(o, Prop::Radius, 0, radius);
    let _ = b.style(o, Prop::BgColor, 0, bg);
    let _ = b.style(o, Prop::BgOpa, 0, opa);
    let _ = b.flags(o, &[], &[Flag::Clickable, Flag::Scrollable]);
    o
}

fn bordered_panel(b: &mut Batch, parent: Obj, w: i32, h: i32, radius: i32, bg: i32, border: i32) -> Obj {
    let o = panel(b, parent, w, h, radius, bg, 255);
    let _ = b.style(o, Prop::BorderWidth, 0, 1);
    let _ = b.style(o, Prop::BorderColor, 0, border);
    o
}

fn tile_btn(b: &mut Batch, parent: Obj, w: i32, h: i32, radius: i32, bg: i32, border: i32) -> Obj {
    let o = bordered_panel(b, parent, w, h, radius, bg, border);
    let _ = b.style(o, Prop::BgColor, PRESSED, TILE_PRESS);
    let _ = b.flags(o, &[Flag::Clickable], &[Flag::Scrollable]);
    let _ = b.events(o, &[Ev::Clicked]);
    o
}

fn make_bar(b: &mut Batch, parent: Obj, w: i32, h: i32, track: i32, ind: i32) -> Obj {
    let bar = b.create(Class::Bar, parent).unwrap_or(ROOT);
    let _ = b.size(bar, w, h);
    let _ = b.style(bar, Prop::Radius, 0, CIRCLE);
    let _ = b.style(bar, Prop::Radius, INDICATOR, CIRCLE);
    let _ = b.style(bar, Prop::BgColor, 0, track);
    let _ = b.style(bar, Prop::BgOpa, 0, 255);
    let _ = b.style(bar, Prop::BgColor, INDICATOR, ind);
    let _ = b.style(bar, Prop::BgOpa, INDICATOR, 255);
    bar
}

fn label(b: &mut Batch, parent: Obj, text: &str, font: i32, color: i32) -> Obj {
    let l = b.create(Class::Label, parent).unwrap_or(ROOT);
    let _ = b.style(l, Prop::TextFont, 0, font);
    let _ = b.style(l, Prop::TextColor, 0, color);
    let _ = b.text(l, text);
    let _ = b.flags(l, &[], &[Flag::Clickable, Flag::Scrollable]);
    l
}
