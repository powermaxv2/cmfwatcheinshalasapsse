// Native LVGL UI v3 for CMF Hub (spacious Nothing/CMF Watch Pro 2 layout + full crown control).
#![cfg(any(target_os = "none", wp2_sim))]

use crate::logic::{clock, duration, size, Text};
use cmf_wp2_app::lv::{Align, Batch, Class, Ev, Flag, LongMode, Lv, Obj, Prop, StockFont, ROOT};
use cmf_wp2_app::stock::{self, CIRCLE, INDICATOR, KNOB, PRESSED};

// Font slots (each opened in its own batch so a missing font never blocks the others).
const F_BODY: i32 = 0; // F24M
const F_TITLE: i32 = 1; // F32M
const F_HERO: i32 = 2; // F48M
const F_SMALL: i32 = 3; // F18M

// Nothing / CMF dark AMOLED palette (RGB565).
const CARD: i32 = 0x18C3; // #181818
const CARD_PRESS: i32 = 0x3186; // #303030
const BORDER: i32 = 0x2966; // #282C30
const ACCENT: i32 = stock::ACCENT; // #FF4519 CMF orange-red
const RED: i32 = 0xD8A4; // #D71921 Nothing red
const RED_DARK: i32 = 0x3800; // deep crimson
const GREEN: i32 = 0x1D47; // #18A838 emerald
const WHITE: i32 = stock::WHITE;
const GREY: i32 = stock::GREY;
const DIM: i32 = 0x4A69;

const CLICKED: i16 = 7; // LV_EVENT_CLICKED

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Action {
    NextTab,
    PlayRow(usize),
    PrevTrack,
    PlayPause,
    NextTrack,
    StopMusic,
    RecToggle,
    RecSync,
    HsToggle,
    HsClients,
    HsBack,
}

pub struct View<'a> {
    pub tab: u8,
    pub status: &'a str,
    // music (3 spacious rows per page; sel_row highlighted by crown)
    pub titles: &'a [&'a str; 3],
    pub list_n: u8,
    pub sel_row: u8,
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
    // hotspot (2 spacious sub-views navigated by crown)
    pub hs_view: u8, // 0 = main stats + big toggle, 1 = clients
    pub hs_known: bool,
    pub hs_on: bool,
    pub hs_backend: u8,
    pub hs_n: u8,
    pub hs_dur: u32,
    pub hs_kb: u32,
    pub hs_limit_kb: u32,
    pub hs_alert: u8,
    pub clients: &'a [(&'a str, u32); 2],
    pub clients_shown: usize,
}

pub struct Ui {
    lv: Lv,
    b: Batch,
    // spacious top header (tap anywhere to switch tab)
    hdr_btn: Obj,
    hdr_dots: [Obj; 3],
    hdr_lbl: Obj,
    // 3 full-screen pages
    page: [Obj; 3],
    // page 0: music list (3 big cards)
    m_list: Obj,
    m_row: [Obj; 3],
    m_row_dot: [Obj; 3],
    m_row_lbl: [Obj; 3],
    m_empty: Obj,
    m_pg_lbl: Obj,
    // page 0: now playing
    m_play: Obj,
    m_vol_arc: Obj,
    m_title_lbl: Obj,
    m_prev_tr: Obj,
    m_pp_btn: Obj,
    m_pp_lbl: Obj,
    m_next_tr: Obj,
    m_vol_lbl: Obj,
    m_stop_btn: Obj,
    // page 1: recorder
    r_time_lbl: Obj,
    r_arc: Obj,
    r_btn: Obj,
    r_btn_lbl: Obj,
    r_bar: Obj,
    r_sync_btn: Obj,
    r_sync_lbl: Obj,
    r_hint_lbl: Obj,
    // page 2: hotspot main view
    h_main: Obj,
    h_dur_val: Obj,
    h_kb_val: Obj,
    h_bar: Obj,
    h_btn: Obj,
    h_btn_lbl: Obj,
    h_sub_lbl: Obj,
    h_cli_btn: Obj,
    h_cli_btn_lbl: Obj,
    // page 2: hotspot clients view
    h_cli: Obj,
    h_cli_hdr: Obj,
    h_cli_row: [Obj; 2],
    h_cli_name: [Obj; 2],
    h_cli_dur: [Obj; 2],
    h_empty: Obj,
    h_back_btn: Obj,
    // toast
    toast: Obj,
}

impl Ui {
    pub fn new(lv: Lv) -> Option<Self> {
        let mut b = Batch::new()?;
        for (slot, font) in [
            (F_BODY as u8, StockFont::F24M),
            (F_TITLE as u8, StockFont::F32M),
            (F_HERO as u8, StockFont::F48M),
            (F_SMALL as u8, StockFont::F18M),
        ] {
            let _ = b.font(slot, font);
            let _ = b.submit(&lv);
        }

        let _ = b.style(ROOT, Prop::TextFont, 0, F_BODY);
        let _ = b.style(ROOT, Prop::TextColor, 0, WHITE);
        let _ = b.submit(&lv);

        let mut page = [ROOT; 3];
        for p in &mut page {
            *p = panel(&mut b, ROOT, 466, 466, 0, 0, 0);
            let _ = b.align(*p, Align::Center, 0, 0);
        }
        let _ = b.submit(&lv);

        // ---- Page 0: Music List (3 huge cards) ----
        let m_list = panel(&mut b, page[0], 466, 466, 0, 0, 0);
        let _ = b.align(m_list, Align::Center, 0, 0);

        let mut m_row = [ROOT; 3];
        let mut m_row_dot = [ROOT; 3];
        let mut m_row_lbl = [ROOT; 3];
        for i in 0..3 {
            let r = pill_btn(&mut b, m_list, 352, 82, 28, CARD, CARD_PRESS);
            let _ = b.align(r, Align::TopMid, 0, 94 + 92 * i as i16);
            let dot = panel(&mut b, r, 12, 12, CIRCLE, ACCENT, 255);
            let _ = b.align(dot, Align::LeftMid, 22, 0);
            let l = label(&mut b, r, "", F_BODY, WHITE);
            let _ = b.size(l, 286, 32);
            let _ = b.long_mode(l, LongMode::Dot);
            let _ = b.align(l, Align::LeftMid, 46, 0);
            m_row[i] = r;
            m_row_dot[i] = dot;
            m_row_lbl[i] = l;
            if b.bytes().len() > 1300 {
                let _ = b.submit(&lv);
            }
        }

        let m_empty = panel(&mut b, m_list, 330, 126, 32, CARD, 255);
        let _ = b.align(m_empty, Align::Center, 0, 12);
        let e1 = label(&mut b, m_empty, "Aucune musique", F_TITLE, WHITE);
        let _ = b.align(e1, Align::TopMid, 0, 26);
        let e2 = label(&mut b, m_empty, "Ouvre CMF Hub sur tel", F_SMALL, GREY);
        let _ = b.align(e2, Align::BottomMid, 0, -24);

        let m_pg_lbl = label(&mut b, m_list, "", F_SMALL, GREY);
        let _ = b.align(m_pg_lbl, Align::BottomMid, 0, -34);
        let _ = b.submit(&lv);

        // ---- Page 0: Now Playing (bezel volume arc + huge transport buttons) ----
        let m_play = panel(&mut b, page[0], 466, 466, 0, 0, 0);
        let _ = b.align(m_play, Align::Center, 0, 0);

        let m_vol_arc = b.create(Class::Arc, m_play).ok()?;
        let _ = b.size(m_vol_arc, 446, 446);
        let _ = b.align(m_vol_arc, Align::Center, 0, 0);
        let _ = b.angles(m_vol_arc, 135, 45, 0);
        let _ = b.style(m_vol_arc, Prop::ArcWidth, 0, 8);
        let _ = b.style(m_vol_arc, Prop::ArcWidth, INDICATOR, 8);
        let _ = b.style(m_vol_arc, Prop::ArcRounded, 0, 1);
        let _ = b.style(m_vol_arc, Prop::ArcRounded, INDICATOR, 1);
        let _ = b.style(m_vol_arc, Prop::ArcColor, 0, DIM);
        let _ = b.style(m_vol_arc, Prop::ArcColor, INDICATOR, ACCENT);
        let _ = b.style(m_vol_arc, Prop::BgOpa, KNOB, 0);
        let _ = b.style(m_vol_arc, Prop::Opa, KNOB, 0);
        let _ = b.flags(m_vol_arc, &[], &[Flag::Clickable, Flag::Scrollable]);

        let m_title_lbl = label(&mut b, m_play, "", F_TITLE, WHITE);
        let _ = b.size(m_title_lbl, 330, 42);
        let _ = b.style(m_title_lbl, Prop::TextAlign, 0, 2);
        let _ = b.long_mode(m_title_lbl, LongMode::ScrollCircular);
        let _ = b.align(m_title_lbl, Align::TopMid, 0, 102);

        let m_prev_tr = pill_btn(&mut b, m_play, 84, 84, CIRCLE, CARD, CARD_PRESS);
        let _ = b.align(m_prev_tr, Align::Center, -120, 8);
        let l = label(&mut b, m_prev_tr, "<<", F_BODY, WHITE);
        let _ = b.align(l, Align::Center, 0, 0);

        let m_pp_btn = pill_btn(&mut b, m_play, 122, 122, CIRCLE, ACCENT, CARD_PRESS);
        let _ = b.align(m_pp_btn, Align::Center, 0, 8);
        let m_pp_lbl = label(&mut b, m_pp_btn, "||", F_TITLE, WHITE);
        let _ = b.align(m_pp_lbl, Align::Center, 0, 0);

        let m_next_tr = pill_btn(&mut b, m_play, 84, 84, CIRCLE, CARD, CARD_PRESS);
        let _ = b.align(m_next_tr, Align::Center, 120, 8);
        let l = label(&mut b, m_next_tr, ">>", F_BODY, WHITE);
        let _ = b.align(l, Align::Center, 0, 0);

        let m_vol_lbl = label(&mut b, m_play, "VOL 60% · Molette", F_SMALL, GREY);
        let _ = b.align(m_vol_lbl, Align::BottomMid, 0, -90);

        let m_stop_btn = pill_btn(&mut b, m_play, 180, 50, CIRCLE, CARD, CARD_PRESS);
        let _ = b.style(m_stop_btn, Prop::BorderWidth, 0, 2);
        let _ = b.style(m_stop_btn, Prop::BorderColor, 0, RED);
        let _ = b.align(m_stop_btn, Align::BottomMid, 0, -30);
        let l = label(&mut b, m_stop_btn, "ARRETER", F_BODY, RED);
        let _ = b.align(l, Align::Center, 0, 0);
        let _ = b.submit(&lv);

        // ---- Page 1: Dictaphone (huge 166px REC circle + level ring) ----
        let r_time_lbl = label(&mut b, page[1], "0:00", F_HERO, WHITE);
        let _ = b.align(r_time_lbl, Align::TopMid, 0, 82);

        let r_arc = b.create(Class::Arc, page[1]).ok()?;
        let _ = b.size(r_arc, 214, 214);
        let _ = b.align(r_arc, Align::Center, 0, 20);
        let _ = b.angles(r_arc, 0, 360, 270);
        let _ = b.style(r_arc, Prop::ArcWidth, 0, 10);
        let _ = b.style(r_arc, Prop::ArcWidth, INDICATOR, 10);
        let _ = b.style(r_arc, Prop::ArcRounded, 0, 1);
        let _ = b.style(r_arc, Prop::ArcRounded, INDICATOR, 1);
        let _ = b.style(r_arc, Prop::ArcColor, 0, CARD_PRESS);
        let _ = b.style(r_arc, Prop::ArcColor, INDICATOR, RED);
        let _ = b.style(r_arc, Prop::BgOpa, KNOB, 0);
        let _ = b.style(r_arc, Prop::Opa, KNOB, 0);
        let _ = b.flags(r_arc, &[], &[Flag::Clickable, Flag::Scrollable]);

        let r_btn = pill_btn(&mut b, page[1], 166, 166, CIRCLE, RED_DARK, CARD_PRESS);
        let _ = b.style(r_btn, Prop::BorderWidth, 0, 4);
        let _ = b.style(r_btn, Prop::BorderColor, 0, RED);
        let _ = b.align(r_btn, Align::Center, 0, 20);
        let r_btn_lbl = label(&mut b, r_btn, "REC", F_TITLE, WHITE);
        let _ = b.align(r_btn_lbl, Align::Center, 0, 0);

        let r_bar = b.create(Class::Bar, page[1]).ok()?;
        let _ = b.size(r_bar, 220, 8);
        let _ = b.align(r_bar, Align::BottomMid, 0, -68);
        let _ = b.style(r_bar, Prop::Radius, 0, CIRCLE);
        let _ = b.style(r_bar, Prop::Radius, INDICATOR, CIRCLE);
        let _ = b.style(r_bar, Prop::BgColor, 0, CARD_PRESS);
        let _ = b.style(r_bar, Prop::BgOpa, 0, 255);
        let _ = b.style(r_bar, Prop::BgColor, INDICATOR, ACCENT);
        let _ = b.style(r_bar, Prop::BgOpa, INDICATOR, 255);

        let r_sync_btn = pill_btn(&mut b, page[1], 224, 50, CIRCLE, CARD, CARD_PRESS);
        let _ = b.style(r_sync_btn, Prop::BorderWidth, 0, 2);
        let _ = b.style(r_sync_btn, Prop::BorderColor, 0, ACCENT);
        let _ = b.align(r_sync_btn, Align::BottomMid, 0, -26);
        let r_sync_lbl = label(&mut b, r_sync_btn, "Envoyer", F_BODY, ACCENT);
        let _ = b.align(r_sync_lbl, Align::Center, 0, 0);

        let r_hint_lbl = label(&mut b, page[1], "Pret · Molette onglet", F_SMALL, GREY);
        let _ = b.align(r_hint_lbl, Align::BottomMid, 0, -34);
        let _ = b.submit(&lv);

        // ---- Page 2: Hotspot Main View (2 huge stat cards + 1 huge toggle button) ----
        let h_main = panel(&mut b, page[2], 466, 466, 0, 0, 0);
        let _ = b.align(h_main, Align::Center, 0, 0);

        let c1 = panel(&mut b, h_main, 168, 102, 28, CARD, 255);
        let _ = b.style(c1, Prop::BorderWidth, 0, 1);
        let _ = b.style(c1, Prop::BorderColor, 0, BORDER);
        let _ = b.align(c1, Align::TopMid, -88, 96);
        let l = label(&mut b, c1, "DUREE", F_SMALL, GREY);
        let _ = b.align(l, Align::TopMid, 0, 14);
        let h_dur_val = label(&mut b, c1, "--", F_TITLE, WHITE);
        let _ = b.align(h_dur_val, Align::BottomMid, 0, -14);

        let c2 = panel(&mut b, h_main, 168, 102, 28, CARD, 255);
        let _ = b.style(c2, Prop::BorderWidth, 0, 1);
        let _ = b.style(c2, Prop::BorderColor, 0, BORDER);
        let _ = b.align(c2, Align::TopMid, 88, 96);
        let l = label(&mut b, c2, "PARTAGE", F_SMALL, GREY);
        let _ = b.align(l, Align::TopMid, 0, 14);
        let h_kb_val = label(&mut b, c2, "--", F_TITLE, ACCENT);
        let _ = b.align(h_kb_val, Align::BottomMid, 0, -14);

        let h_bar = b.create(Class::Bar, h_main).ok()?;
        let _ = b.size(h_bar, 290, 6);
        let _ = b.align(h_bar, Align::TopMid, 0, 208);
        let _ = b.style(h_bar, Prop::Radius, 0, CIRCLE);
        let _ = b.style(h_bar, Prop::Radius, INDICATOR, CIRCLE);
        let _ = b.style(h_bar, Prop::BgColor, 0, CARD_PRESS);
        let _ = b.style(h_bar, Prop::BgOpa, 0, 255);
        let _ = b.style(h_bar, Prop::BgColor, INDICATOR, ACCENT);
        let _ = b.style(h_bar, Prop::BgOpa, INDICATOR, 255);

        let h_btn = pill_btn(&mut b, h_main, 304, 84, CIRCLE, CARD, CARD_PRESS);
        let _ = b.style(h_btn, Prop::BorderWidth, 0, 3);
        let _ = b.style(h_btn, Prop::BorderColor, 0, ACCENT);
        let _ = b.align(h_btn, Align::TopMid, 0, 226);
        let h_btn_lbl = label(&mut b, h_btn, "LANCER", F_TITLE, WHITE);
        let _ = b.align(h_btn_lbl, Align::Center, 0, 0);

        let h_sub_lbl = label(&mut b, h_main, "", F_SMALL, GREY);
        let _ = b.align(h_sub_lbl, Align::TopMid, 0, 320);

        let h_cli_btn = pill_btn(&mut b, h_main, 232, 46, CIRCLE, CARD, CARD_PRESS);
        let _ = b.align(h_cli_btn, Align::BottomMid, 0, -28);
        let h_cli_btn_lbl = label(&mut b, h_cli_btn, "Appareils · Molette", F_SMALL, ACCENT);
        let _ = b.align(h_cli_btn_lbl, Align::Center, 0, 0);
        let _ = b.submit(&lv);

        // ---- Page 2: Hotspot Clients Sub-view (crown down) ----
        let h_cli = panel(&mut b, page[2], 466, 466, 0, 0, 0);
        let _ = b.align(h_cli, Align::Center, 0, 0);

        let h_cli_hdr = label(&mut b, h_cli, "APPAREILS (0)", F_SMALL, ACCENT);
        let _ = b.align(h_cli_hdr, Align::TopMid, 0, 92);

        let mut h_cli_row = [ROOT; 2];
        let mut h_cli_name = [ROOT; 2];
        let mut h_cli_dur = [ROOT; 2];
        for i in 0..2 {
            let r = panel(&mut b, h_cli, 344, 92, 28, CARD, 255);
            let _ = b.style(r, Prop::BorderWidth, 0, 1);
            let _ = b.style(r, Prop::BorderColor, 0, BORDER);
            let _ = b.align(r, Align::TopMid, 0, 126 + 104 * i as i16);
            let n = label(&mut b, r, "", F_BODY, WHITE);
            let _ = b.size(n, 300, 32);
            let _ = b.long_mode(n, LongMode::Dot);
            let _ = b.align(n, Align::TopLeft, 22, 16);
            let d = label(&mut b, r, "", F_BODY, ACCENT);
            let _ = b.align(d, Align::BottomLeft, 22, -14);
            h_cli_row[i] = r;
            h_cli_name[i] = n;
            h_cli_dur[i] = d;
        }

        let h_empty = label(&mut b, h_cli, "Aucun appareil", F_BODY, GREY);
        let _ = b.align(h_empty, Align::Center, 0, 0);

        let h_back_btn = pill_btn(&mut b, h_cli, 190, 48, CIRCLE, CARD, CARD_PRESS);
        let _ = b.align(h_back_btn, Align::BottomMid, 0, -28);
        let bl = label(&mut b, h_back_btn, "RETOUR", F_BODY, WHITE);
        let _ = b.align(bl, Align::Center, 0, 0);
        let _ = b.submit(&lv);

        // ---- Wide Top Header (tap anywhere in 260x66 zone to cycle tabs) ----
        let hdr_btn = pill_btn(&mut b, ROOT, 260, 66, 24, 0, CARD_PRESS);
        let _ = b.style(hdr_btn, Prop::BgOpa, 0, 0);
        let _ = b.align(hdr_btn, Align::TopMid, 0, 14);

        let dxs = [-18i16, 0, 18];
        let mut hdr_dots = [ROOT; 3];
        for i in 0..3 {
            let d = panel(&mut b, hdr_btn, 8, 6, CIRCLE, DIM, 255);
            let _ = b.align(d, Align::TopMid, dxs[i], 8);
            hdr_dots[i] = d;
        }
        let hdr_lbl = label(&mut b, hdr_btn, "MUSIQUE", F_BODY, ACCENT);
        let _ = b.align(hdr_lbl, Align::BottomMid, 0, -6);

        let toast = label(&mut b, ROOT, "", F_SMALL, RED);
        let _ = b.align(toast, Align::BottomMid, 0, -4);
        let _ = b.submit(&lv);

        Some(Ui {
            lv,
            b,
            hdr_btn,
            hdr_dots,
            hdr_lbl,
            page,
            m_list,
            m_row,
            m_row_dot,
            m_row_lbl,
            m_empty,
            m_pg_lbl,
            m_play,
            m_vol_arc,
            m_title_lbl,
            m_prev_tr,
            m_pp_btn,
            m_pp_lbl,
            m_next_tr,
            m_vol_lbl,
            m_stop_btn,
            r_time_lbl,
            r_arc,
            r_btn,
            r_btn_lbl,
            r_bar,
            r_sync_btn,
            r_sync_lbl,
            r_hint_lbl,
            h_main,
            h_dur_val,
            h_kb_val,
            h_bar,
            h_btn,
            h_btn_lbl,
            h_sub_lbl,
            h_cli_btn,
            h_cli_btn_lbl,
            h_cli,
            h_cli_hdr,
            h_cli_row,
            h_cli_name,
            h_cli_dur,
            h_empty,
            h_back_btn,
            toast,
        })
    }

    pub fn action(&self, handle: u16, ev: i16) -> Option<Action> {
        if ev != CLICKED {
            return None;
        }
        if handle == self.hdr_btn.0 {
            return Some(Action::NextTab);
        }
        for i in 0..3 {
            if handle == self.m_row[i].0 {
                return Some(Action::PlayRow(i));
            }
        }
        if handle == self.m_prev_tr.0 {
            return Some(Action::PrevTrack);
        }
        if handle == self.m_pp_btn.0 {
            return Some(Action::PlayPause);
        }
        if handle == self.m_next_tr.0 {
            return Some(Action::NextTrack);
        }
        if handle == self.m_stop_btn.0 {
            return Some(Action::StopMusic);
        }
        if handle == self.r_btn.0 {
            return Some(Action::RecToggle);
        }
        if handle == self.r_sync_btn.0 {
            return Some(Action::RecSync);
        }
        if handle == self.h_btn.0 {
            return Some(Action::HsToggle);
        }
        if handle == self.h_cli_btn.0 {
            return Some(Action::HsClients);
        }
        if handle == self.h_back_btn.0 {
            return Some(Action::HsBack);
        }
        None
    }

    fn flush_if_needed(&mut self) {
        if self.b.bytes().len() > 1300 {
            let _ = self.b.submit(&self.lv);
        }
    }

    pub fn sync(&mut self, v: &View<'_>) {
        let names = ["MUSIQUE", "MICRO", "HOTSPOT"];
        let _ = self.b.text(self.hdr_lbl, names[v.tab.min(2) as usize]);
        for i in 0..3 {
            let on = i as u8 == v.tab;
            let _ = self.b.size(self.hdr_dots[i], if on { 20 } else { 6 }, 6);
            let _ = self.b.style(self.hdr_dots[i], Prop::BgColor, 0, if on { ACCENT } else { DIM });
            set_visible(&mut self.b, self.page[i], on);
        }
        self.flush_if_needed();

        match v.tab {
            0 => self.sync_music(v),
            1 => self.sync_rec(v),
            _ => self.sync_hotspot(v),
        }

        let has_toast = !v.status.is_empty();
        set_visible(&mut self.b, self.toast, has_toast);
        if has_toast {
            let _ = self.b.text(self.toast, v.status);
        }
        let _ = self.b.submit(&self.lv);
    }

    fn sync_music(&mut self, v: &View<'_>) {
        let playing = v.state != 0;
        set_visible(&mut self.b, self.m_list, !playing);
        set_visible(&mut self.b, self.m_play, playing);
        if !playing {
            let empty = v.list_n == 0;
            set_visible(&mut self.b, self.m_empty, empty);
            for i in 0..3 {
                let show = i < v.list_n as usize;
                set_visible(&mut self.b, self.m_row[i], show);
                if show {
                    let sel = i as u8 == v.sel_row;
                    let _ = self.b.style(self.m_row[i], Prop::BorderWidth, 0, if sel { 2 } else { 0 });
                    let _ = self.b.style(self.m_row[i], Prop::BorderColor, 0, ACCENT);
                    let _ = self.b.style(self.m_row_dot[i], Prop::BgColor, 0, if sel { ACCENT } else { DIM });
                    let _ = self.b.text(self.m_row_lbl[i], v.titles[i]);
                }
            }
            let mut pg = Text::<24>::new();
            if v.list_total > 0 {
                let cur = (v.list_off + u16::from(v.sel_row) + 1).min(v.list_total);
                pg.num(u32::from(cur));
                pg.str("/");
                pg.num(u32::from(v.list_total));
                pg.str(" · Molette");
            }
            let _ = self.b.text(self.m_pg_lbl, pg.as_str());
        } else {
            let _ = self.b.value(self.m_vol_arc, i32::from(v.volume), false);
            let _ = self.b.text(self.m_title_lbl, if v.playing.is_empty() { "Musique" } else { v.playing });
            let _ = self.b.text(self.m_pp_lbl, if v.state == 2 { ">" } else { "||" });
            let mut vol = Text::<24>::new();
            vol.str("VOL ");
            vol.num(u32::from(v.volume));
            vol.str("% · Molette");
            let _ = self.b.text(self.m_vol_lbl, vol.as_str());
        }
        self.flush_if_needed();
    }

    fn sync_rec(&mut self, v: &View<'_>) {
        let mut t = Text::<16>::new();
        clock(&mut t, if v.recording { v.rec_secs } else { 0 });
        let _ = self.b.text(self.r_time_lbl, t.as_str());
        let _ = self.b.style(self.r_time_lbl, Prop::TextColor, 0, if v.recording { RED } else { WHITE });

        let lvl = if v.recording { ((v.rec_level * 100) / 8000).clamp(6, 100) } else { 0 };
        let _ = self.b.value(self.r_arc, lvl, false);

        if v.recording {
            let _ = self.b.style(self.r_btn, Prop::BgColor, 0, RED);
            let _ = self.b.style(self.r_btn, Prop::BorderWidth, 0, 0);
            let _ = self.b.text(self.r_btn_lbl, "STOP");
        } else {
            let _ = self.b.style(self.r_btn, Prop::BgColor, 0, RED_DARK);
            let _ = self.b.style(self.r_btn, Prop::BorderWidth, 0, 4);
            let _ = self.b.text(self.r_btn_lbl, "REC");
        }

        set_visible(&mut self.b, self.r_bar, v.tx_active);
        if v.tx_active {
            let _ = self.b.value(self.r_bar, i32::from(v.tx_pct), false);
            set_visible(&mut self.b, self.r_sync_btn, false);
            set_visible(&mut self.b, self.r_hint_lbl, true);
            let mut s = Text::<24>::new();
            s.str("Envoi ");
            s.num(u32::from(v.tx_pct));
            s.str("%");
            let _ = self.b.text(self.r_hint_lbl, s.as_str());
        } else if !v.recording && v.memos_n > 0 {
            set_visible(&mut self.b, self.r_sync_btn, true);
            set_visible(&mut self.b, self.r_hint_lbl, false);
            let mut s = Text::<24>::new();
            s.str("Envoyer (");
            s.num(u32::from(v.memos_n));
            s.str(")");
            let _ = self.b.text(self.r_sync_lbl, s.as_str());
        } else {
            set_visible(&mut self.b, self.r_sync_btn, false);
            set_visible(&mut self.b, self.r_hint_lbl, true);
            let _ = self.b.text(
                self.r_hint_lbl,
                if v.recording { "Enregistrement..." } else { "Pret · Molette onglet" },
            );
        }
        self.flush_if_needed();
    }

    fn sync_hotspot(&mut self, v: &View<'_>) {
        let show_cli = v.hs_view != 0;
        set_visible(&mut self.b, self.h_main, !show_cli);
        set_visible(&mut self.b, self.h_cli, show_cli);

        if !show_cli {
            if !v.hs_known {
                let _ = self.b.text(self.h_dur_val, "--");
                let _ = self.b.text(self.h_kb_val, "--");
                set_visible(&mut self.b, self.h_bar, false);
                let _ = self.b.style(self.h_btn, Prop::BgColor, 0, CARD);
                let _ = self.b.style(self.h_btn, Prop::BorderWidth, 0, 2);
                let _ = self.b.style(self.h_btn, Prop::BorderColor, 0, DIM);
                let _ = self.b.text(self.h_btn_lbl, "HOTSPOT");
                let _ = self.b.text(self.h_sub_lbl, "En attente du tel...");
                set_visible(&mut self.b, self.h_cli_btn, false);
                return;
            }
            if v.hs_on {
                let mut d = Text::<16>::new();
                duration(&mut d, v.hs_dur);
                let _ = self.b.text(self.h_dur_val, d.as_str());
                let mut k = Text::<16>::new();
                size(&mut k, v.hs_kb);
                let _ = self.b.text(self.h_kb_val, k.as_str());
            } else {
                let _ = self.b.text(self.h_dur_val, "0s");
                let _ = self.b.text(self.h_kb_val, "0 Mo");
            }

            let show_bar = v.hs_on && v.hs_limit_kb > 0;
            set_visible(&mut self.b, self.h_bar, show_bar);
            if show_bar {
                let pct = ((v.hs_kb * 100) / v.hs_limit_kb).min(100) as i32;
                let _ = self.b.value(self.h_bar, pct, false);
                let _ = self.b.style(self.h_bar, Prop::BgColor, INDICATOR, if v.hs_alert != 0 { RED } else { ACCENT });
            }

            if v.hs_alert != 0 {
                let _ = self.b.style(self.h_btn, Prop::BgColor, 0, RED);
                let _ = self.b.style(self.h_btn, Prop::BorderWidth, 0, 0);
                let _ = self.b.text(self.h_btn_lbl, "SEUIL DEPASSE");
            } else if v.hs_on {
                let _ = self.b.style(self.h_btn, Prop::BgColor, 0, GREEN);
                let _ = self.b.style(self.h_btn, Prop::BorderWidth, 0, 0);
                let _ = self.b.text(self.h_btn_lbl, "COUPER");
            } else {
                let _ = self.b.style(self.h_btn, Prop::BgColor, 0, CARD);
                let _ = self.b.style(self.h_btn, Prop::BorderWidth, 0, 3);
                let _ = self.b.style(self.h_btn, Prop::BorderColor, 0, ACCENT);
                let _ = self.b.text(self.h_btn_lbl, "LANCER");
            }

            let _ = self.b.text(
                self.h_sub_lbl,
                if v.hs_backend == 0 { "Sans Shizuku: reglages tel" } else { "" },
            );

            set_visible(&mut self.b, self.h_cli_btn, v.hs_on);
            if v.hs_on {
                let mut cl = Text::<24>::new();
                cl.num(u32::from(v.hs_n));
                cl.str(" appareil(s) · Molette");
                let _ = self.b.text(self.h_cli_btn_lbl, cl.as_str());
            }
        } else {
            let mut hdr = Text::<24>::new();
            hdr.str("APPAREILS (");
            hdr.num(u32::from(v.hs_n));
            hdr.str(")");
            let _ = self.b.text(self.h_cli_hdr, hdr.as_str());

            let has_cli = v.hs_on && v.clients_shown > 0;
            set_visible(&mut self.b, self.h_empty, !has_cli);
            for i in 0..2 {
                let show = v.hs_on && i < v.clients_shown;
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
        self.flush_if_needed();
    }
}

fn set_visible(b: &mut Batch, obj: Obj, show: bool) {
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

fn pill_btn(b: &mut Batch, parent: Obj, w: i32, h: i32, radius: i32, bg: i32, pressed: i32) -> Obj {
    let o = panel(b, parent, w, h, radius, bg, 255);
    let _ = b.style(o, Prop::BgColor, PRESSED, pressed);
    let _ = b.style(o, Prop::BgOpa, PRESSED, 255);
    let _ = b.flags(o, &[Flag::Clickable], &[Flag::Scrollable]);
    let _ = b.events(o, &[Ev::Clicked]);
    o
}

fn label(b: &mut Batch, parent: Obj, text: &str, font: i32, color: i32) -> Obj {
    let l = b.create(Class::Label, parent).unwrap_or(ROOT);
    let _ = b.style(l, Prop::TextFont, 0, font);
    let _ = b.style(l, Prop::TextColor, 0, color);
    let _ = b.text(l, text);
    let _ = b.flags(l, &[], &[Flag::Clickable, Flag::Scrollable]);
    l
}
