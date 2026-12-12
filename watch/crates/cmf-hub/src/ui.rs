// True native CMF Watch Pro 2 LVGL UI (v4): stock::page + native crown scroll + spacious stock cards.
#![cfg(any(target_os = "none", wp2_sim))]

use crate::logic::{clock, duration, size, Text};
use cmf_wp2_app::lv::{Align, Batch, Class, Ev, Flag, LongMode, Lv, Obj, Prop, StockFont, ROOT};
use cmf_wp2_app::stock::{
    self, ACCENT, CIRCLE, GREY, ICON, ICON_X, INDICATOR, KNOB, LETTER_BG, PAD_R, PRESSED, ROW_BG, ROW_H,
    ROW_PRESSED, ROW_W, TEXT_X, WHITE,
};

// Font slots: slot 0 = stock::FONT (F32M), plus 3 helper sizes.
const F_SYS: i32 = stock::FONT as i32; // F32M
const F24: i32 = 1; // F24M
const F18: i32 = 2; // F18M
const F48: i32 = 3; // F48M

// Extra colors on top of stock palette (RGB565).
const RED: i32 = 0xD8A4; // Nothing red #D71921
const RED_DARK: i32 = 0x3800;
const GREEN: i32 = 0x1D47; // emerald #18A838
const DIM: i32 = 0x4A69;

const CLICKED: i16 = 7;

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Screen {
    Home,
    MusicList,
    MusicPlay,
    Rec,
    Hotspot,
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
    RecToggle,
    RecSync,
    HsToggle,
}

pub struct View<'a> {
    pub screen: Screen,
    pub phone_heard: bool,
    pub status: &'a str,
    // music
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
    // hotspot
    pub hs_known: bool,
    pub hs_on: bool,
    pub hs_busy: bool,
    pub hs_backend: u8, // 0 = none, 1 = Shizuku, 2 = Accessibility
    pub hs_n: u8,
    pub hs_dur: u32,
    pub hs_kb: u32,
    pub hs_limit_kb: u32,
    pub hs_alert: u8,
    pub clients: &'a [(&'a str, u32); 8],
    pub client_n: usize,
}

pub struct Ui {
    lv: Lv,
    b: Batch,
    cur: Option<Screen>,
    page: Obj,
    back_btn: [Obj; 2],
    // Home handles
    home_row: [Obj; 3],
    home_det: [Obj; 3],
    home_link: Obj,
    home_link_lbl: Obj,
    // MusicList handles
    m_empty: Obj,
    m_empty_lbl: Obj,
    m_row: [Obj; 8],
    m_row_lbl: [Obj; 8],
    m_prev_pg: Obj,
    m_next_pg: Obj,
    // MusicPlay handles
    m_vol_arc: Obj,
    m_title: Obj,
    m_prev_tr: Obj,
    m_pp_btn: Obj,
    m_pp_lbl: Obj,
    m_next_tr: Obj,
    m_vol_lbl: Obj,
    m_stop_btn: Obj,
    // Rec handles
    r_time: Obj,
    r_arc: Obj,
    r_btn: Obj,
    r_btn_lbl: Obj,
    r_bar: Obj,
    r_sync_btn: Obj,
    r_sync_lbl: Obj,
    r_hint: Obj,
    // Hotspot handles
    h_btn: Obj,
    h_btn_lbl: Obj,
    h_dur: Obj,
    h_kb: Obj,
    h_bar: Obj,
    h_hint: Obj,
    h_cli_hdr: Obj,
    h_cli_row: [Obj; 8],
    h_cli_name: [Obj; 8],
    h_cli_dur: [Obj; 8],
}

impl Ui {
    pub fn new(lv: Lv) -> Option<Self> {
        let mut b = Batch::new()?;
        // Open fonts in their own batches so a missing font never cancels the rest.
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
            home_row: [ROOT; 3],
            home_det: [ROOT; 3],
            home_link: ROOT,
            home_link_lbl: ROOT,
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
            r_btn_lbl: ROOT,
            r_bar: ROOT,
            r_sync_btn: ROOT,
            r_sync_lbl: ROOT,
            r_hint: ROOT,
            h_btn: ROOT,
            h_btn_lbl: ROOT,
            h_dur: ROOT,
            h_kb: ROOT,
            h_bar: ROOT,
            h_hint: ROOT,
            h_cli_hdr: ROOT,
            h_cli_row: [ROOT; 8],
            h_cli_name: [ROOT; 8],
            h_cli_dur: [ROOT; 8],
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
                if self.home_row[0].0 == h {
                    return Some(Action::Open(Screen::MusicList));
                }
                if self.home_row[1].0 == h {
                    return Some(Action::Open(Screen::Rec));
                }
                if self.home_row[2].0 == h {
                    return Some(Action::Open(Screen::Hotspot));
                }
                if self.home_link.0 == h {
                    return Some(Action::RetryLink);
                }
            }
            Screen::MusicList => {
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
            }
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
        self.home_row = [ROOT; 3];
        self.home_det = [ROOT; 3];
        self.home_link = ROOT;
        self.home_link_lbl = ROOT;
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
        self.r_btn_lbl = ROOT;
        self.r_bar = ROOT;
        self.r_sync_btn = ROOT;
        self.r_sync_lbl = ROOT;
        self.r_hint = ROOT;
        self.h_btn = ROOT;
        self.h_btn_lbl = ROOT;
        self.h_dur = ROOT;
        self.h_kb = ROOT;
        self.h_bar = ROOT;
        self.h_hint = ROOT;
        self.h_cli_hdr = ROOT;
        self.h_cli_row = [ROOT; 8];
        self.h_cli_name = [ROOT; 8];
        self.h_cli_dur = [ROOT; 8];
    }

    pub fn sync(&mut self, v: &View<'_>) {
        if self.cur != Some(v.screen) {
            self.clear_screen();
            match v.screen {
                Screen::Home => self.build_home(),
                Screen::MusicList => self.build_music_list(),
                Screen::MusicPlay => self.build_music_play(),
                Screen::Rec => self.build_rec(),
                Screen::Hotspot => self.build_hotspot(),
            }
            self.cur = Some(v.screen);
            let _ = self.b.submit(&self.lv);
        }
        match v.screen {
            Screen::Home => self.update_home(v),
            Screen::MusicList => self.update_music_list(v),
            Screen::MusicPlay => self.update_music_play(v),
            Screen::Rec => self.update_rec(v),
            Screen::Hotspot => self.update_hotspot(v),
        }
        let _ = self.b.submit(&self.lv);
    }

    // ==================== BUILD SCREENS ====================

    fn build_home(&mut self) {
        let Ok((page, _bar)) = stock::page(&mut self.b) else { return };
        self.page = page;
        let _ = stock::title(&mut self.b, page, "CMF Hub");

        let items = [
            ("M", ACCENT, "Musique"),
            ("D", RED, "Dictaphone"),
            ("H", GREEN, "Hotspot"),
        ];
        for (i, (letter, col, name)) in items.iter().enumerate() {
            self.flush_room();
            let (row, det) = menu_row(&mut self.b, page, letter, *col, name);
            self.home_row[i] = row;
            self.home_det[i] = det;
        }
        self.flush_room();
        let (btn, lbl) = stock_btn(&mut self.b, page, 84, ROW_BG, "Tel en attente...");
        let _ = self.b.style(lbl, Prop::TextFont, 0, F24);
        self.home_link = btn;
        self.home_link_lbl = lbl;
    }

    fn build_music_list(&mut self) {
        let Ok((page, _bar)) = stock::page(&mut self.b) else { return };
        self.page = page;
        if let Ok(t) = stock::title(&mut self.b, page, "Musique") {
            let _ = self.b.flags(t, &[Flag::Clickable], &[]);
            let _ = self.b.events(t, &[Ev::Clicked]);
            self.back_btn[0] = t;
        }

        let (empty, elbl) = stock_btn(&mut self.b, page, 112, ROW_BG, "Aucune musique");
        let _ = self.b.style(elbl, Prop::TextFont, 0, F24);
        let _ = self.b.style(elbl, Prop::TextColor, 0, GREY);
        self.m_empty = empty;
        self.m_empty_lbl = elbl;

        for i in 0..8 {
            self.flush_room();
            let c = stock::card(&mut self.b, page, 94).unwrap_or(ROOT);
            let _ = self.b.style(c, Prop::BgColor, PRESSED, ROW_PRESSED);
            let _ = self.b.events(c, &[Ev::Clicked]);
            let dot = panel(&mut self.b, c, 12, 12, CIRCLE, ACCENT, 255);
            let _ = self.b.align(dot, Align::LeftMid, 28, 0);
            let l = label(&mut self.b, c, "", F24, WHITE);
            let _ = self.b.size(l, 344, 34);
            let _ = self.b.long_mode(l, LongMode::Dot);
            let _ = self.b.align(l, Align::LeftMid, 54, 0);
            self.m_row[i] = c;
            self.m_row_lbl[i] = l;
        }

        self.flush_room();
        let (pbtn, _) = stock_btn(&mut self.b, page, 84, ROW_BG, "Page precedente");
        self.m_prev_pg = pbtn;
        let (nbtn, _) = stock_btn(&mut self.b, page, 84, ROW_BG, "Page suivante");
        self.m_next_pg = nbtn;
        let (bk, _) = stock_btn(&mut self.b, page, 84, ROW_BG, "Retour");
        self.back_btn[1] = bk;
    }

    fn build_music_play(&mut self) {
        let page = panel(&mut self.b, ROOT, 466, 466, 0, 0, 0);
        let _ = self.b.align(page, Align::Center, 0, 0);
        self.page = page;

        let arc = self.b.create(Class::Arc, page).unwrap_or(ROOT);
        let _ = self.b.size(arc, 446, 446);
        let _ = self.b.align(arc, Align::Center, 0, 0);
        let _ = self.b.angles(arc, 135, 45, 0);
        let _ = self.b.style(arc, Prop::ArcWidth, 0, 8);
        let _ = self.b.style(arc, Prop::ArcWidth, INDICATOR, 8);
        let _ = self.b.style(arc, Prop::ArcRounded, 0, 1);
        let _ = self.b.style(arc, Prop::ArcRounded, INDICATOR, 1);
        let _ = self.b.style(arc, Prop::ArcColor, 0, DIM);
        let _ = self.b.style(arc, Prop::ArcColor, INDICATOR, ACCENT);
        let _ = self.b.style(arc, Prop::BgOpa, KNOB, 0);
        let _ = self.b.style(arc, Prop::Opa, KNOB, 0);
        let _ = self.b.flags(arc, &[], &[Flag::Clickable, Flag::Scrollable]);
        self.m_vol_arc = arc;

        let title = label(&mut self.b, page, "", F_SYS, WHITE);
        let _ = self.b.size(title, 330, 44);
        let _ = self.b.style(title, Prop::TextAlign, 0, 2);
        let _ = self.b.long_mode(title, LongMode::ScrollCircular);
        let _ = self.b.align(title, Align::TopMid, 0, 62);
        self.m_title = title;

        let prev = circle_btn(&mut self.b, page, 86, ROW_BG, "<<", F24);
        let _ = self.b.align(prev, Align::Center, -124, 6);
        self.m_prev_tr = prev;

        let pp = panel(&mut self.b, page, 130, 130, CIRCLE, ACCENT, 255);
        let _ = self.b.style(pp, Prop::BgColor, PRESSED, ROW_PRESSED);
        let _ = self.b.flags(pp, &[Flag::Clickable], &[Flag::Scrollable]);
        let _ = self.b.events(pp, &[Ev::Clicked]);
        let _ = self.b.align(pp, Align::Center, 0, 6);
        let ppl = label(&mut self.b, pp, "||", F_SYS, WHITE);
        let _ = self.b.align(ppl, Align::Center, 0, 0);
        self.m_pp_btn = pp;
        self.m_pp_lbl = ppl;

        let next = circle_btn(&mut self.b, page, 86, ROW_BG, ">>", F24);
        let _ = self.b.align(next, Align::Center, 124, 6);
        self.m_next_tr = next;

        let vl = label(&mut self.b, page, "VOL 60%", F18, GREY);
        let _ = self.b.align(vl, Align::BottomMid, 0, -98);
        self.m_vol_lbl = vl;

        let stop = panel(&mut self.b, page, 196, 56, CIRCLE, ROW_BG, 255);
        let _ = self.b.style(stop, Prop::BorderWidth, 0, 2);
        let _ = self.b.style(stop, Prop::BorderColor, 0, RED);
        let _ = self.b.style(stop, Prop::BgColor, PRESSED, ROW_PRESSED);
        let _ = self.b.flags(stop, &[Flag::Clickable], &[Flag::Scrollable]);
        let _ = self.b.events(stop, &[Ev::Clicked]);
        let _ = self.b.align(stop, Align::BottomMid, 0, -32);
        let sl = label(&mut self.b, stop, "ARRETER", F24, RED);
        let _ = self.b.align(sl, Align::Center, 0, 0);
        self.m_stop_btn = stop;
    }

    fn build_rec(&mut self) {
        let page = panel(&mut self.b, ROOT, 466, 466, 0, 0, 0);
        let _ = self.b.align(page, Align::Center, 0, 0);
        self.page = page;

        let t = label(&mut self.b, page, "Dictaphone", F24, ACCENT);
        let _ = self.b.align(t, Align::TopMid, 0, 42);
        let _ = self.b.flags(t, &[Flag::Clickable], &[]);
        let _ = self.b.events(t, &[Ev::Clicked]);
        self.back_btn[0] = t;

        let tm = label(&mut self.b, page, "0:00", F48, WHITE);
        let _ = self.b.align(tm, Align::TopMid, 0, 78);
        self.r_time = tm;

        let arc = self.b.create(Class::Arc, page).unwrap_or(ROOT);
        let _ = self.b.size(arc, 214, 214);
        let _ = self.b.align(arc, Align::Center, 0, 18);
        let _ = self.b.angles(arc, 0, 360, 270);
        let _ = self.b.style(arc, Prop::ArcWidth, 0, 10);
        let _ = self.b.style(arc, Prop::ArcWidth, INDICATOR, 10);
        let _ = self.b.style(arc, Prop::ArcRounded, 0, 1);
        let _ = self.b.style(arc, Prop::ArcRounded, INDICATOR, 1);
        let _ = self.b.style(arc, Prop::ArcColor, 0, ROW_PRESSED);
        let _ = self.b.style(arc, Prop::ArcColor, INDICATOR, RED);
        let _ = self.b.style(arc, Prop::BgOpa, KNOB, 0);
        let _ = self.b.style(arc, Prop::Opa, KNOB, 0);
        let _ = self.b.flags(arc, &[], &[Flag::Clickable, Flag::Scrollable]);
        self.r_arc = arc;

        let btn = panel(&mut self.b, page, 166, 166, CIRCLE, RED_DARK, 255);
        let _ = self.b.style(btn, Prop::BorderWidth, 0, 4);
        let _ = self.b.style(btn, Prop::BorderColor, 0, RED);
        let _ = self.b.style(btn, Prop::BgColor, PRESSED, ROW_PRESSED);
        let _ = self.b.flags(btn, &[Flag::Clickable], &[Flag::Scrollable]);
        let _ = self.b.events(btn, &[Ev::Clicked]);
        let _ = self.b.align(btn, Align::Center, 0, 18);
        let bl = label(&mut self.b, btn, "REC", F_SYS, WHITE);
        let _ = self.b.align(bl, Align::Center, 0, 0);
        self.r_btn = btn;
        self.r_btn_lbl = bl;

        let bar = self.b.create(Class::Bar, page).unwrap_or(ROOT);
        let _ = self.b.size(bar, 220, 8);
        let _ = self.b.align(bar, Align::BottomMid, 0, -72);
        let _ = self.b.style(bar, Prop::Radius, 0, CIRCLE);
        let _ = self.b.style(bar, Prop::Radius, INDICATOR, CIRCLE);
        let _ = self.b.style(bar, Prop::BgColor, 0, ROW_PRESSED);
        let _ = self.b.style(bar, Prop::BgOpa, 0, 255);
        let _ = self.b.style(bar, Prop::BgColor, INDICATOR, ACCENT);
        let _ = self.b.style(bar, Prop::BgOpa, INDICATOR, 255);
        self.r_bar = bar;

        let sync = panel(&mut self.b, page, 224, 52, CIRCLE, ROW_BG, 255);
        let _ = self.b.style(sync, Prop::BorderWidth, 0, 2);
        let _ = self.b.style(sync, Prop::BorderColor, 0, ACCENT);
        let _ = self.b.style(sync, Prop::BgColor, PRESSED, ROW_PRESSED);
        let _ = self.b.flags(sync, &[Flag::Clickable], &[Flag::Scrollable]);
        let _ = self.b.events(sync, &[Ev::Clicked]);
        let _ = self.b.align(sync, Align::BottomMid, 0, -24);
        let sl = label(&mut self.b, sync, "Envoyer", F24, ACCENT);
        let _ = self.b.align(sl, Align::Center, 0, 0);
        self.r_sync_btn = sync;
        self.r_sync_lbl = sl;

        let hint = label(&mut self.b, page, "Pret · 5 min max", F18, GREY);
        let _ = self.b.align(hint, Align::BottomMid, 0, -34);
        self.r_hint = hint;
    }

    fn build_hotspot(&mut self) {
        let Ok((page, _bar)) = stock::page(&mut self.b) else { return };
        self.page = page;
        if let Ok(t) = stock::title(&mut self.b, page, "Point d'acces") {
            let _ = self.b.flags(t, &[Flag::Clickable], &[]);
            let _ = self.b.events(t, &[Ev::Clicked]);
            self.back_btn[0] = t;
        }

        // 1. Huge ON/OFF Pill Button
        let (btn, blbl) = stock_btn(&mut self.b, page, 102, ACCENT, "Lancer hotspot");
        self.h_btn = btn;
        self.h_btn_lbl = blbl;

        // 2. Big Stats Card (Duration + Data + Quota Bar)
        let stats = stock::card(&mut self.b, page, 136).unwrap_or(ROOT);
        let l1 = label(&mut self.b, stats, "DUREE", F18, GREY);
        let _ = self.b.align(l1, Align::TopLeft, 36, 18);
        let dv = label(&mut self.b, stats, "--", F_SYS, WHITE);
        let _ = self.b.align(dv, Align::TopLeft, 36, 48);
        self.h_dur = dv;

        let l2 = label(&mut self.b, stats, "PARTAGE", F18, GREY);
        let _ = self.b.align(l2, Align::TopRight, -36, 18);
        let kv = label(&mut self.b, stats, "--", F_SYS, ACCENT);
        let _ = self.b.align(kv, Align::TopRight, -36, 48);
        self.h_kb = kv;

        let bar = self.b.create(Class::Bar, stats).unwrap_or(ROOT);
        let _ = self.b.size(bar, 360, 8);
        let _ = self.b.align(bar, Align::BottomMid, 0, -18);
        let _ = self.b.style(bar, Prop::Radius, 0, CIRCLE);
        let _ = self.b.style(bar, Prop::Radius, INDICATOR, CIRCLE);
        let _ = self.b.style(bar, Prop::BgColor, 0, ROW_PRESSED);
        let _ = self.b.style(bar, Prop::BgOpa, 0, 255);
        let _ = self.b.style(bar, Prop::BgColor, INDICATOR, ACCENT);
        let _ = self.b.style(bar, Prop::BgOpa, INDICATOR, 255);
        self.h_bar = bar;

        // 3. Backend / Link status line
        let hint = label(&mut self.b, page, "", F18, GREY);
        let _ = self.b.size(hint, ROW_W - 24, 42);
        let _ = self.b.style(hint, Prop::TextAlign, 0, 2);
        self.h_hint = hint;

        // 4. Connected Clients Header + up to 8 cards
        let ch = label(&mut self.b, page, "Appareils (0)", F24, GREY);
        let _ = self.b.size(ch, ROW_W, 36);
        let _ = self.b.style(ch, Prop::TextAlign, 0, 2);
        self.h_cli_hdr = ch;

        for i in 0..8 {
            self.flush_room();
            let c = stock::card(&mut self.b, page, 92).unwrap_or(ROOT);
            let n = label(&mut self.b, c, "", F24, WHITE);
            let _ = self.b.size(n, 260, 34);
            let _ = self.b.long_mode(n, LongMode::Dot);
            let _ = self.b.align(n, Align::LeftMid, 28, 0);
            let d = label(&mut self.b, c, "", F24, ACCENT);
            let _ = self.b.align(d, Align::RightMid, -28, 0);
            self.h_cli_row[i] = c;
            self.h_cli_name[i] = n;
            self.h_cli_dur[i] = d;
        }

        self.flush_room();
        let (bk, _) = stock_btn(&mut self.b, page, 84, ROW_BG, "Retour");
        self.back_btn[1] = bk;
    }

    // ==================== UPDATE IN PLACE ====================

    fn update_home(&mut self, v: &View<'_>) {
        // Music detail
        let mut md = Text::<16>::new();
        if v.state == 1 {
            md.str("Play");
        } else if v.state == 2 {
            md.str("Pause");
        } else if v.list_total > 0 {
            md.num(u32::from(v.list_total));
        }
        let _ = self.b.text(self.home_det[0], md.as_str());

        // Rec detail
        let mut rd = Text::<16>::new();
        if v.recording {
            rd.str("REC");
        } else if v.memos_n > 0 {
            rd.num(u32::from(v.memos_n));
        } else {
            rd.str("Pret");
        }
        let _ = self.b.text(self.home_det[1], rd.as_str());

        // Hotspot detail
        let hd = if !v.phone_heard || !v.hs_known {
            "?"
        } else if v.hs_on {
            "Actif"
        } else {
            "Off"
        };
        let _ = self.b.text(self.home_det[2], hd);
        let _ = self.b.style(
            self.home_det[2],
            Prop::TextColor,
            0,
            if v.hs_on { GREEN } else { GREY },
        );

        // Phone link footer
        if v.phone_heard {
            let _ = self.b.text(self.home_link_lbl, "Telephone connecte");
            let _ = self.b.style(self.home_link_lbl, Prop::TextColor, 0, GREEN);
        } else {
            let _ = self.b.text(self.home_link_lbl, "Ouvrir CMF Hub (tel)");
            let _ = self.b.style(self.home_link_lbl, Prop::TextColor, 0, ACCENT);
        }
    }

    fn update_music_list(&mut self, v: &View<'_>) {
        let empty = v.list_n == 0;
        set_visible(&mut self.b, self.m_empty, empty);
        if empty {
            let msg = if !v.phone_heard {
                "Tel non connecte\nOuvre CMF Hub"
            } else {
                "Aucune musique\nAutoriser sur tel"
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
        vol.str("% · Molette");
        let _ = self.b.text(self.m_vol_lbl, vol.as_str());
    }

    fn update_rec(&mut self, v: &View<'_>) {
        let mut t = Text::<16>::new();
        clock(&mut t, if v.recording { v.rec_secs } else { 0 });
        let _ = self.b.text(self.r_time, t.as_str());
        let _ = self.b.style(self.r_time, Prop::TextColor, 0, if v.recording { RED } else { WHITE });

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
                "Enregistrement..."
            } else {
                "Pret · 5 min max"
            };
            let _ = self.b.text(self.r_hint, msg);
        }
    }

    fn update_hotspot(&mut self, v: &View<'_>) {
        if !v.phone_heard || !v.hs_known {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, ROW_BG);
            let _ = self.b.text(self.h_btn_lbl, "Tel non connecte");
            let _ = self.b.text(self.h_dur, "--");
            let _ = self.b.text(self.h_kb, "--");
            set_visible(&mut self.b, self.h_bar, false);
            let _ = self.b.text(self.h_hint, "Ouvre CMF Hub sur le tel\n(touche pour reessayer)");
            let _ = self.b.text(self.h_cli_hdr, "Appareils");
            for i in 0..8 {
                set_visible(&mut self.b, self.h_cli_row[i], false);
            }
            return;
        }

        if v.hs_busy {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, ROW_PRESSED);
            let _ = self.b.text(self.h_btn_lbl, if v.hs_on { "Arret..." } else { "Lancement..." });
        } else if v.hs_alert != 0 {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, RED);
            let _ = self.b.text(self.h_btn_lbl, "Seuil depasse");
        } else if v.hs_on {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, GREEN);
            let _ = self.b.text(self.h_btn_lbl, "Couper hotspot");
        } else {
            let _ = self.b.style(self.h_btn, Prop::BgColor, 0, ACCENT);
            let _ = self.b.text(self.h_btn_lbl, "Lancer hotspot");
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
            1 => "Shizuku (veille OK)",
            2 => "Param. systeme (veille OK)",
            _ => "Autorisez Param. + Shizuku\ndans CMF Hub (tel)",
        };
        let _ = self.b.text(self.h_hint, hint);

        let mut hdr = Text::<24>::new();
        hdr.str("Appareils (");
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
}

// ==================== STOCK WIDGET HELPERS ====================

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

fn menu_row(b: &mut Batch, parent: Obj, letter: &str, badge_col: i32, title: &str) -> (Obj, Obj) {
    let row = stock::card(b, parent, ROW_H).unwrap_or(ROOT);
    let _ = b.style(row, Prop::BgColor, PRESSED, ROW_PRESSED);
    let _ = b.events(row, &[Ev::Clicked]);

    let circle = panel(b, row, ICON, ICON, CIRCLE, badge_col, 255);
    let _ = b.align(circle, Align::LeftMid, ICON_X as i16, 0);
    let lt = label(b, circle, letter, F_SYS, WHITE);
    let _ = b.align(lt, Align::Center, 0, 0);

    let name = label(b, row, title, F_SYS, WHITE);
    let _ = b.align(name, Align::LeftMid, TEXT_X as i16, 0);

    let det = label(b, row, "", F24, GREY);
    let _ = b.align(det, Align::RightMid, -PAD_R as i16, 0);
    (row, det)
}

fn stock_btn(b: &mut Batch, parent: Obj, h: i32, bg: i32, text: &str) -> (Obj, Obj) {
    let c = stock::card(b, parent, h).unwrap_or(ROOT);
    let _ = b.style(c, Prop::Radius, 0, h / 2);
    let _ = b.style(c, Prop::BgColor, 0, bg);
    let _ = b.style(c, Prop::BgColor, PRESSED, if bg == ROW_BG { ROW_PRESSED } else { LETTER_BG });
    let _ = b.events(c, &[Ev::Clicked]);
    let l = label(b, c, text, F_SYS, WHITE);
    let _ = b.style(l, Prop::TextAlign, 0, 2);
    let _ = b.align(l, Align::Center, 0, 0);
    (c, l)
}

fn circle_btn(b: &mut Batch, parent: Obj, side: i32, bg: i32, text: &str, font: i32) -> Obj {
    let o = panel(b, parent, side, side, CIRCLE, bg, 255);
    let _ = b.style(o, Prop::BgColor, PRESSED, ROW_PRESSED);
    let _ = b.flags(o, &[Flag::Clickable], &[Flag::Scrollable]);
    let _ = b.events(o, &[Ev::Clicked]);
    let l = label(b, o, text, font, WHITE);
    let _ = b.align(l, Align::Center, 0, 0);
    o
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

fn label(b: &mut Batch, parent: Obj, text: &str, font: i32, color: i32) -> Obj {
    let l = b.create(Class::Label, parent).unwrap_or(ROOT);
    let _ = b.style(l, Prop::TextFont, 0, font);
    let _ = b.style(l, Prop::TextColor, 0, color);
    let _ = b.text(l, text);
    let _ = b.flags(l, &[], &[Flag::Clickable, Flag::Scrollable]);
    l
}
