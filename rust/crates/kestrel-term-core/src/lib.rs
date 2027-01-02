#![allow(clippy::needless_range_loop)]

use bitflags::bitflags;
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;
use vte::{Params, Parser, Perform};

bitflags! {
    #[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
    pub struct CellFlags: u16 {
        const BOLD      = 0x0001;
        const ITALIC    = 0x0002;
        const UNDERLINE = 0x0004;
        const INVERSE   = 0x0008;
        const STRIKE    = 0x0010;
        const DIM       = 0x0020;
        /// Lead cell of a double-width (CJK / fullwidth / wide emoji) character
        const WIDE      = 0x0040;
        /// Trailing continuation cell of a double-width character
        const WIDE_CONT = 0x0080;
    }
}

/// Computes standard terminal column display width (0, 1, or 2) for Unicode characters.
/// Covers CJK ideographs, punctuation, fullwidth forms, Kana, Hangul, wide emoji, and combining marks.
#[inline]
pub fn char_display_width(c: char) -> usize {
    let cp = c as u32;
    if cp < 0x20 || (0x7F..0xA0).contains(&cp) {
        return 0;
    }
    // Combining marks & zero-width format characters
    if matches!(
        cp,
        0x0300..=0x036F
            | 0x1AB0..=0x1AFF
            | 0x1DC0..=0x1DFF
            | 0x200B..=0x200F
            | 0x202A..=0x202E
            | 0x2060..=0x206F
            | 0x20D0..=0x20FF
            | 0xFE00..=0xFE0F
            | 0xFE20..=0xFE2F
            | 0xFEFF
            | 0xE0100..=0xE01EF
    ) {
        return 0;
    }
    // East Asian Wide & Fullwidth ranges + common wide Emoji blocks
    if matches!(
        cp,
        0x1100..=0x115F
            | 0x231A..=0x231B
            | 0x2329..=0x232A
            | 0x23E9..=0x23EC
            | 0x23F0
            | 0x23F3
            | 0x25FD..=0x25FE
            | 0x2614..=0x2615
            | 0x2648..=0x2653
            | 0x267F
            | 0x2693
            | 0x26A1
            | 0x26AA..=0x26AB
            | 0x26BD..=0x26BE
            | 0x26C4..=0x26C5
            | 0x26CE
            | 0x26D4
            | 0x26EA
            | 0x26F2..=0x26F3
            | 0x26F5
            | 0x26FA
            | 0x26FD
            | 0x2705
            | 0x270A..=0x270B
            | 0x2728
            | 0x274C
            | 0x274E
            | 0x2753..=0x2755
            | 0x2757
            | 0x2795..=0x2797
            | 0x27B0
            | 0x27BF
            | 0x2B1B..=0x2B1C
            | 0x2B50
            | 0x2B55
            | 0x2E80..=0x303E
            | 0x3041..=0x33FF
            | 0x3400..=0x4DBF
            | 0x4E00..=0xA4CF
            | 0xA960..=0xA97F
            | 0xAC00..=0xD7A3
            | 0xF900..=0xFAFF
            | 0xFE10..=0xFE19
            | 0xFE30..=0xFE6F
            | 0xFF01..=0xFF60
            | 0xFFE0..=0xFFE6
            | 0x1F300..=0x1F64F
            | 0x1F680..=0x1F6FF
            | 0x1F900..=0x1FAFF
            | 0x20000..=0x3FFFD
    ) {
        return 2;
    }
    1
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct RgbColor {
    pub r: u8,
    pub g: u8,
    pub b: u8,
}

impl RgbColor {
    /// Kestrel Carbon Obsidian terminal defaults
    pub const DEFAULT_FG: Self = Self {
        r: 236,
        g: 239,
        b: 244,
    };
    pub const DEFAULT_BG: Self = Self { r: 8, g: 9, b: 11 };

    #[inline]
    pub fn to_argb_u32(self) -> u32 {
        0xFF00_0000 | ((self.r as u32) << 16) | ((self.g as u32) << 8) | (self.b as u32)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct Cell {
    pub ch: char,
    pub fg: RgbColor,
    pub bg: RgbColor,
    pub flags: CellFlags,
}

impl Default for Cell {
    fn default() -> Self {
        Self {
            ch: ' ',
            fg: RgbColor::DEFAULT_FG,
            bg: RgbColor::DEFAULT_BG,
            flags: CellFlags::empty(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TerminalSnapshot {
    pub cols: usize,
    pub rows: usize,
    pub cursor_col: usize,
    pub cursor_row: usize,
    pub cursor_visible: bool,
    pub alt_screen: bool,
    pub title: String,
    pub dirty_rows: Vec<usize>,
    pub lines: Vec<String>,
}

/// High-refresh VT100/xterm-256color/TrueColor terminal grid engine supporting full-screen TUI
/// editors (`nano`, `vim`, `neovim`, `htop`, `tmux`): DECSTBM scroll regions, VPA/CHA, IL/DL,
/// ICH/DCH/ECH, RI, 256-color & 24-bit RGB SGR, alternate screen, and zero-JSON binary frame export.
pub struct TerminalEngine {
    parser: Parser,
    state: GridState,
}

struct GridState {
    cols: usize,
    rows: usize,
    cursor_col: usize,
    cursor_row: usize,
    saved_col: usize,
    saved_row: usize,
    cursor_visible: bool,
    wrap_pending: bool,
    scroll_top: usize,
    scroll_bottom: usize,
    grid: Vec<Vec<Cell>>,
    alt_grid: Vec<Vec<Cell>>,
    alt_screen: bool,
    alt_saved_col: usize,
    alt_saved_row: usize,
    scrollback: VecDeque<Vec<Cell>>,
    max_scrollback: usize,
    scroll_offset: usize,
    dirty_rows: Vec<bool>,
    cur_fg: RgbColor,
    cur_bg: RgbColor,
    cur_flags: CellFlags,
    title: String,
    pending_clipboard_b64: Option<String>,
    pending_responses: Vec<u8>,
}

impl GridState {
    fn new(cols: usize, rows: usize, max_scrollback: usize) -> Self {
        let cols = cols.max(1);
        let rows = rows.max(1);
        Self {
            cols,
            rows,
            cursor_col: 0,
            cursor_row: 0,
            saved_col: 0,
            saved_row: 0,
            cursor_visible: true,
            wrap_pending: false,
            scroll_top: 0,
            scroll_bottom: rows - 1,
            grid: vec![vec![Cell::default(); cols]; rows],
            alt_grid: vec![vec![Cell::default(); cols]; rows],
            alt_screen: false,
            alt_saved_col: 0,
            alt_saved_row: 0,
            scrollback: VecDeque::with_capacity(max_scrollback.min(4096)),
            max_scrollback,
            scroll_offset: 0,
            dirty_rows: vec![true; rows],
            cur_fg: RgbColor::DEFAULT_FG,
            cur_bg: RgbColor::DEFAULT_BG,
            cur_flags: CellFlags::empty(),
            title: "Kestrel".to_string(),
            pending_clipboard_b64: None,
            pending_responses: Vec::new(),
        }
    }

    #[inline]
    fn blank_cell(&self) -> Cell {
        Cell {
            ch: ' ',
            fg: self.cur_fg,
            bg: self.cur_bg,
            flags: CellFlags::empty(),
        }
    }

    fn active_grid_mut(&mut self) -> &mut Vec<Vec<Cell>> {
        if self.alt_screen {
            &mut self.alt_grid
        } else {
            &mut self.grid
        }
    }

    fn active_grid(&self) -> &Vec<Vec<Cell>> {
        if self.alt_screen {
            &self.alt_grid
        } else {
            &self.grid
        }
    }

    fn mark_dirty(&mut self, row: usize) {
        if row < self.dirty_rows.len() {
            self.dirty_rows[row] = true;
        }
    }

    fn mark_all_dirty(&mut self) {
        self.dirty_rows.fill(true);
    }

    fn scroll_region_up(&mut self, top: usize, bottom: usize, count: usize) {
        let cols = self.cols;
        let top = top.min(self.rows - 1);
        let bottom = bottom.min(self.rows - 1);
        if top > bottom {
            return;
        }
        let n = count.min(bottom - top + 1);
        let blank = self.blank_cell();
        for _ in 0..n {
            if !self.alt_screen && top == 0 && bottom == self.rows - 1 {
                let evicted = self.grid.remove(0);
                if self.scrollback.len() >= self.max_scrollback {
                    self.scrollback.pop_front();
                }
                self.scrollback.push_back(evicted);
                self.grid.push(vec![blank; cols]);
            } else {
                let grid = self.active_grid_mut();
                grid.remove(top);
                grid.insert(bottom, vec![blank; cols]);
            }
        }
        self.mark_all_dirty();
    }

    fn scroll_region_down(&mut self, top: usize, bottom: usize, count: usize) {
        let cols = self.cols;
        let top = top.min(self.rows - 1);
        let bottom = bottom.min(self.rows - 1);
        if top > bottom {
            return;
        }
        let n = count.min(bottom - top + 1);
        let blank = self.blank_cell();
        let grid = self.active_grid_mut();
        for _ in 0..n {
            grid.remove(bottom);
            grid.insert(top, vec![blank; cols]);
        }
        self.mark_all_dirty();
    }

    fn linefeed(&mut self) {
        self.wrap_pending = false;
        if self.cursor_row == self.scroll_bottom {
            self.scroll_region_up(self.scroll_top, self.scroll_bottom, 1);
        } else if self.cursor_row + 1 < self.rows {
            self.cursor_row += 1;
        }
    }

    fn reverse_index(&mut self) {
        self.wrap_pending = false;
        if self.cursor_row == self.scroll_top {
            self.scroll_region_down(self.scroll_top, self.scroll_bottom, 1);
        } else {
            self.cursor_row = self.cursor_row.saturating_sub(1);
        }
    }

    fn apply_sgr(&mut self, params: &[u16]) {
        if params.is_empty() {
            self.reset_attrs();
            return;
        }
        let mut i = 0;
        while i < params.len() {
            match params[i] {
                0 => self.reset_attrs(),
                1 => self.cur_flags.insert(CellFlags::BOLD),
                2 => self.cur_flags.insert(CellFlags::DIM),
                3 => self.cur_flags.insert(CellFlags::ITALIC),
                4 => self.cur_flags.insert(CellFlags::UNDERLINE),
                7 => self.cur_flags.insert(CellFlags::INVERSE),
                9 => self.cur_flags.insert(CellFlags::STRIKE),
                22 => self.cur_flags.remove(CellFlags::BOLD | CellFlags::DIM),
                23 => self.cur_flags.remove(CellFlags::ITALIC),
                24 => self.cur_flags.remove(CellFlags::UNDERLINE),
                27 => self.cur_flags.remove(CellFlags::INVERSE),
                29 => self.cur_flags.remove(CellFlags::STRIKE),
                30..=37 => self.cur_fg = xterm256_color((params[i] - 30) as u8),
                38 if i + 2 < params.len() && params[i + 1] == 5 => {
                    self.cur_fg = xterm256_color(params[i + 2] as u8);
                    i += 2;
                }
                38 if i + 4 < params.len() && params[i + 1] == 2 => {
                    self.cur_fg = RgbColor {
                        r: params[i + 2] as u8,
                        g: params[i + 3] as u8,
                        b: params[i + 4] as u8,
                    };
                    i += 4;
                }
                39 => self.cur_fg = RgbColor::DEFAULT_FG,
                40..=47 => self.cur_bg = xterm256_color((params[i] - 40) as u8),
                48 if i + 2 < params.len() && params[i + 1] == 5 => {
                    self.cur_bg = xterm256_color(params[i + 2] as u8);
                    i += 2;
                }
                48 if i + 4 < params.len() && params[i + 1] == 2 => {
                    self.cur_bg = RgbColor {
                        r: params[i + 2] as u8,
                        g: params[i + 3] as u8,
                        b: params[i + 4] as u8,
                    };
                    i += 4;
                }
                49 => self.cur_bg = RgbColor::DEFAULT_BG,
                90..=97 => self.cur_fg = xterm256_color((params[i] - 90 + 8) as u8),
                100..=107 => self.cur_bg = xterm256_color((params[i] - 100 + 8) as u8),
                _ => {}
            }
            i += 1;
        }
    }

    fn reset_attrs(&mut self) {
        self.cur_fg = RgbColor::DEFAULT_FG;
        self.cur_bg = RgbColor::DEFAULT_BG;
        self.cur_flags = CellFlags::empty();
    }
}

fn xterm256_color(idx: u8) -> RgbColor {
    // Bespoke Kestrel Carbon palette for ANSI 0..15
    const ANSI16: [(u8, u8, u8); 16] = [
        (23, 26, 32),    // 0 Black (Carbon)
        (255, 90, 54),   // 1 Red (Kestrel Vermilion)
        (46, 229, 157),  // 2 Green (Signal Mint)
        (245, 165, 36),  // 3 Yellow (Solar Amber)
        (96, 165, 250),  // 4 Blue
        (192, 132, 252), // 5 Magenta
        (56, 189, 248),  // 6 Cyan
        (228, 232, 238), // 7 White (Titanium)
        (98, 108, 124),  // 8 Bright Black
        (255, 122, 92),  // 9 Bright Red
        (82, 242, 180),  // 10 Bright Green
        (252, 196, 86),  // 11 Bright Yellow
        (134, 189, 255), // 12 Bright Blue
        (216, 168, 255), // 13 Bright Magenta
        (114, 214, 252), // 14 Bright Cyan
        (248, 250, 252), // 15 Bright White
    ];
    if idx < 16 {
        let (r, g, b) = ANSI16[idx as usize];
        return RgbColor { r, g, b };
    }
    if idx < 232 {
        let v = idx - 16;
        let r = v / 36;
        let g = (v % 36) / 6;
        let b = v % 6;
        let scale = |c: u8| if c == 0 { 0 } else { 55 + c * 40 };
        return RgbColor {
            r: scale(r),
            g: scale(g),
            b: scale(b),
        };
    }
    let gray = 8 + (idx - 232) * 10;
    RgbColor {
        r: gray,
        g: gray,
        b: gray,
    }
}

impl Perform for GridState {
    fn print(&mut self, c: char) {
        let width = char_display_width(c);
        if width == 0 {
            return;
        }
        let cols = self.cols;
        if self.wrap_pending {
            self.wrap_pending = false;
            self.cursor_col = 0;
            self.linefeed();
        }
        if width == 2 && cols >= 2 && self.cursor_col + 1 >= cols {
            // Wide character doesn't fit in the last column: blank trailing cell and wrap first
            let row = self.cursor_row;
            let col = self.cursor_col;
            let blank = self.blank_cell();
            self.active_grid_mut()[row][col] = blank;
            self.mark_dirty(row);
            self.cursor_col = 0;
            self.linefeed();
        }

        let row = self.cursor_row;
        let col = self.cursor_col;
        let blank = self.blank_cell();

        // If overwriting either half of an existing wide char, clear its orphaned partner cell
        {
            let line = &mut self.active_grid_mut()[row];
            if line[col].flags.contains(CellFlags::WIDE_CONT) && col > 0 {
                line[col - 1] = blank;
            } else if line[col].flags.contains(CellFlags::WIDE) && col + 1 < cols {
                line[col + 1] = blank;
            }
            if width == 2
                && col + 1 < cols
                && line[col + 1].flags.contains(CellFlags::WIDE)
                && col + 2 < cols
            {
                line[col + 2] = blank;
            }
        }

        if width == 2 && col + 1 < cols {
            let lead = Cell {
                ch: c,
                fg: self.cur_fg,
                bg: self.cur_bg,
                flags: self.cur_flags | CellFlags::WIDE,
            };
            let cont = Cell {
                ch: '\0',
                fg: self.cur_fg,
                bg: self.cur_bg,
                flags: self.cur_flags | CellFlags::WIDE_CONT,
            };
            let line = &mut self.active_grid_mut()[row];
            line[col] = lead;
            line[col + 1] = cont;
            self.mark_dirty(row);
            if self.cursor_col + 2 >= cols {
                self.wrap_pending = true;
                self.cursor_col = cols - 1;
            } else {
                self.cursor_col += 2;
            }
        } else {
            let cell = Cell {
                ch: c,
                fg: self.cur_fg,
                bg: self.cur_bg,
                flags: self.cur_flags,
            };
            self.active_grid_mut()[row][col] = cell;
            self.mark_dirty(row);
            if self.cursor_col + 1 >= cols {
                self.wrap_pending = true;
            } else {
                self.cursor_col += 1;
            }
        }
    }

    fn execute(&mut self, byte: u8) {
        match byte {
            b'\r' => {
                self.cursor_col = 0;
                self.wrap_pending = false;
            }
            b'\n' | 0x0b | 0x0c => self.linefeed(),
            0x08 => {
                self.wrap_pending = false;
                self.cursor_col = self.cursor_col.saturating_sub(1);
            }
            b'\t' => {
                self.wrap_pending = false;
                let next_tab = ((self.cursor_col / 8) + 1) * 8;
                self.cursor_col = next_tab.min(self.cols - 1);
            }
            _ => {}
        }
    }

    fn esc_dispatch(&mut self, intermediates: &[u8], _ignore: bool, byte: u8) {
        if !intermediates.is_empty() {
            return;
        }
        match byte {
            b'M' => self.reverse_index(),
            b'D' => self.linefeed(),
            b'E' => {
                self.cursor_col = 0;
                self.linefeed();
            }
            b'7' => {
                self.saved_col = self.cursor_col;
                self.saved_row = self.cursor_row;
            }
            b'8' => {
                self.cursor_col = self.saved_col.min(self.cols - 1);
                self.cursor_row = self.saved_row.min(self.rows - 1);
                self.wrap_pending = false;
            }
            b'c' => {
                let cols = self.cols;
                let rows = self.rows;
                self.reset_attrs();
                self.scroll_top = 0;
                self.scroll_bottom = rows - 1;
                self.cursor_col = 0;
                self.cursor_row = 0;
                self.wrap_pending = false;
                self.alt_screen = false;
                self.grid = vec![vec![Cell::default(); cols]; rows];
                self.mark_all_dirty();
            }
            _ => {}
        }
    }

    fn csi_dispatch(&mut self, params: &Params, intermediates: &[u8], _ignore: bool, action: char) {
        let flat: Vec<u16> = params
            .iter()
            .map(|p| p.first().copied().unwrap_or(0))
            .collect();
        let p0 = flat.first().copied().unwrap_or(0) as usize;
        let p1 = flat.get(1).copied().unwrap_or(0) as usize;

        match (intermediates, action) {
            ([], 'm') => self.apply_sgr(&flat),
            ([], 'H') | ([], 'f') => {
                self.cursor_row = p0.saturating_sub(1).min(self.rows - 1);
                self.cursor_col = p1.saturating_sub(1).min(self.cols - 1);
                self.wrap_pending = false;
            }
            ([], 'A') => {
                self.cursor_row = self.cursor_row.saturating_sub(p0.max(1));
                self.wrap_pending = false;
            }
            ([], 'B') | ([], 'e') => {
                self.cursor_row = (self.cursor_row + p0.max(1)).min(self.rows - 1);
                self.wrap_pending = false;
            }
            ([], 'C') | ([], 'a') => {
                self.cursor_col = (self.cursor_col + p0.max(1)).min(self.cols - 1);
                self.wrap_pending = false;
            }
            ([], 'D') => {
                self.cursor_col = self.cursor_col.saturating_sub(p0.max(1));
                self.wrap_pending = false;
            }
            ([], 'E') => {
                self.cursor_row = (self.cursor_row + p0.max(1)).min(self.rows - 1);
                self.cursor_col = 0;
                self.wrap_pending = false;
            }
            ([], 'F') => {
                self.cursor_row = self.cursor_row.saturating_sub(p0.max(1));
                self.cursor_col = 0;
                self.wrap_pending = false;
            }
            ([], 'G') | ([], '`') => {
                self.cursor_col = p0.saturating_sub(1).min(self.cols - 1);
                self.wrap_pending = false;
            }
            ([], 'd') => {
                self.cursor_row = p0.saturating_sub(1).min(self.rows - 1);
                self.wrap_pending = false;
            }
            ([], 's') => {
                self.saved_col = self.cursor_col;
                self.saved_row = self.cursor_row;
            }
            ([], 'u') => {
                self.cursor_col = self.saved_col.min(self.cols - 1);
                self.cursor_row = self.saved_row.min(self.rows - 1);
                self.wrap_pending = false;
            }
            // DECSTBM: Set Top and Bottom Margins (critical for nano / vim / tmux!)
            ([], 'r') => {
                let top = if p0 == 0 {
                    0
                } else {
                    (p0 - 1).min(self.rows - 1)
                };
                let bottom = if p1 == 0 {
                    self.rows - 1
                } else {
                    (p1 - 1).min(self.rows - 1)
                };
                if top < bottom {
                    self.scroll_top = top;
                    self.scroll_bottom = bottom;
                } else {
                    self.scroll_top = 0;
                    self.scroll_bottom = self.rows - 1;
                }
                self.cursor_row = 0;
                self.cursor_col = 0;
                self.wrap_pending = false;
            }
            // Insert / Delete Lines within scroll region
            ([], 'L') => {
                if self.cursor_row >= self.scroll_top && self.cursor_row <= self.scroll_bottom {
                    self.scroll_region_down(self.cursor_row, self.scroll_bottom, p0.max(1));
                }
            }
            ([], 'M') => {
                if self.cursor_row >= self.scroll_top && self.cursor_row <= self.scroll_bottom {
                    self.scroll_region_up(self.cursor_row, self.scroll_bottom, p0.max(1));
                }
            }
            // Scroll Up / Down explicitly
            ([], 'S') => self.scroll_region_up(self.scroll_top, self.scroll_bottom, p0.max(1)),
            ([], 'T') => self.scroll_region_down(self.scroll_top, self.scroll_bottom, p0.max(1)),
            // Insert / Delete / Erase Characters on current line (nano/vim line editing)
            ([], '@') => {
                let n = p0.max(1).min(self.cols - self.cursor_col);
                let row = self.cursor_row;
                let col = self.cursor_col;
                let cols = self.cols;
                let blank = self.blank_cell();
                let line = &mut self.active_grid_mut()[row];
                for _ in 0..n {
                    line.insert(col, blank);
                    line.truncate(cols);
                }
                self.mark_dirty(row);
            }
            ([], 'P') => {
                let n = p0.max(1).min(self.cols - self.cursor_col);
                let row = self.cursor_row;
                let col = self.cursor_col;
                let blank = self.blank_cell();
                let line = &mut self.active_grid_mut()[row];
                for _ in 0..n {
                    line.remove(col);
                    line.push(blank);
                }
                self.mark_dirty(row);
            }
            ([], 'X') => {
                let n = p0.max(1).min(self.cols - self.cursor_col);
                let row = self.cursor_row;
                let col = self.cursor_col;
                let blank = self.blank_cell();
                let line = &mut self.active_grid_mut()[row];
                for c in col..(col + n) {
                    line[c] = blank;
                }
                self.mark_dirty(row);
            }
            ([], 'J') => {
                let cols = self.cols;
                let rows = self.rows;
                let blank = self.blank_cell();
                match p0 {
                    1 => {
                        let row = self.cursor_row;
                        let col = self.cursor_col;
                        let grid = self.active_grid_mut();
                        for r in 0..row {
                            grid[r] = vec![blank; cols];
                        }
                        for c in 0..=col.min(cols - 1) {
                            grid[row][c] = blank;
                        }
                        self.mark_all_dirty();
                    }
                    2 | 3 => {
                        let grid = self.active_grid_mut();
                        for r in 0..rows {
                            grid[r] = vec![blank; cols];
                        }
                        self.mark_all_dirty();
                    }
                    _ => {
                        let row = self.cursor_row;
                        let col = self.cursor_col;
                        let grid = self.active_grid_mut();
                        for c in col..cols {
                            grid[row][c] = blank;
                        }
                        for r in (row + 1)..rows {
                            grid[r] = vec![blank; cols];
                        }
                        self.mark_all_dirty();
                    }
                }
            }
            ([], 'K') => {
                let row = self.cursor_row;
                let col = self.cursor_col;
                let cols = self.cols;
                let blank = self.blank_cell();
                let grid = self.active_grid_mut();
                match p0 {
                    0 => {
                        for c in col..cols {
                            grid[row][c] = blank;
                        }
                    }
                    1 => {
                        for c in 0..=col.min(cols - 1) {
                            grid[row][c] = blank;
                        }
                    }
                    2 => {
                        grid[row] = vec![blank; cols];
                    }
                    _ => {}
                }
                self.mark_dirty(row);
            }
            ([], 'n') => match p0 {
                6 => {
                    let resp = format!("\x1b[{};{}R", self.cursor_row + 1, self.cursor_col + 1);
                    self.pending_responses.extend_from_slice(resp.as_bytes());
                }
                5 => {
                    self.pending_responses.extend_from_slice(b"\x1b[0n");
                }
                _ => {}
            },
            ([], 'c') if p0 == 0 => {
                self.pending_responses.extend_from_slice(b"\x1b[?62;c");
            }
            ([b'?'], 'h') => {
                for &mode in &flat {
                    match mode {
                        25 => self.cursor_visible = true,
                        1049 | 47 | 1047 if !self.alt_screen => {
                            self.alt_saved_col = self.cursor_col;
                            self.alt_saved_row = self.cursor_row;
                            self.alt_screen = true;
                            self.alt_grid = vec![vec![Cell::default(); self.cols]; self.rows];
                            self.scroll_top = 0;
                            self.scroll_bottom = self.rows - 1;
                            self.cursor_col = 0;
                            self.cursor_row = 0;
                            self.wrap_pending = false;
                            self.mark_all_dirty();
                        }
                        _ => {}
                    }
                }
            }
            ([b'?'], 'l') => {
                for &mode in &flat {
                    match mode {
                        25 => self.cursor_visible = false,
                        1049 | 47 | 1047 if self.alt_screen => {
                            self.alt_screen = false;
                            self.cursor_col = self.alt_saved_col.min(self.cols - 1);
                            self.cursor_row = self.alt_saved_row.min(self.rows - 1);
                            self.scroll_top = 0;
                            self.scroll_bottom = self.rows - 1;
                            self.wrap_pending = false;
                            self.mark_all_dirty();
                        }
                        _ => {}
                    }
                }
            }
            _ => {}
        }
    }

    fn osc_dispatch(&mut self, params: &[&[u8]], _bell_terminated: bool) {
        if params.is_empty() {
            return;
        }
        match params[0] {
            b"0" | b"2" if params.len() >= 2 => {
                if let Ok(t) = std::str::from_utf8(params[1]) {
                    self.title = t.to_string();
                }
            }
            b"52" if params.len() >= 3 => {
                if let Ok(b64) = std::str::from_utf8(params[2]) {
                    self.pending_clipboard_b64 = Some(b64.to_string());
                }
            }
            _ => {}
        }
    }
}

impl TerminalEngine {
    pub fn new(cols: usize, rows: usize) -> Self {
        Self {
            parser: Parser::new(),
            state: GridState::new(cols, rows, 5000),
        }
    }

    pub fn feed_bytes(&mut self, bytes: &[u8]) {
        self.parser.advance(&mut self.state, bytes);
    }

    pub fn resize(&mut self, cols: usize, rows: usize) {
        let cols = cols.max(1);
        let rows = rows.max(1);
        let mut new_grid = vec![vec![Cell::default(); cols]; rows];
        for (r, row_cells) in self.state.grid.iter().enumerate().take(rows) {
            for (c, cell) in row_cells.iter().enumerate().take(cols) {
                new_grid[r][c] = *cell;
            }
        }
        let mut new_alt = vec![vec![Cell::default(); cols]; rows];
        for (r, row_cells) in self.state.alt_grid.iter().enumerate().take(rows) {
            for (c, cell) in row_cells.iter().enumerate().take(cols) {
                new_alt[r][c] = *cell;
            }
        }
        self.state.grid = new_grid;
        self.state.alt_grid = new_alt;
        self.state.cols = cols;
        self.state.rows = rows;
        self.state.scroll_top = 0;
        self.state.scroll_bottom = rows - 1;
        self.state.cursor_col = self.state.cursor_col.min(cols - 1);
        self.state.cursor_row = self.state.cursor_row.min(rows - 1);
        self.state.wrap_pending = false;
        self.state.scroll_offset = self.state.scroll_offset.min(self.state.scrollback.len());
        self.state.dirty_rows = vec![true; rows];
    }

    /// Scrolls the viewport up (positive delta) or down (negative delta) through scrollback history.
    /// Returns the new scroll offset (0 = live bottom).
    pub fn scroll_view(&mut self, delta_lines: i32) -> usize {
        if self.state.alt_screen {
            self.state.scroll_offset = 0;
            return 0;
        }
        let max_off = self.state.scrollback.len();
        let next = if delta_lines >= 0 {
            self.state
                .scroll_offset
                .saturating_add(delta_lines as usize)
                .min(max_off)
        } else {
            self.state
                .scroll_offset
                .saturating_sub(delta_lines.unsigned_abs() as usize)
        };
        self.state.scroll_offset = next;
        self.state.mark_all_dirty();
        next
    }

    pub fn reset_scroll_view(&mut self) {
        if self.state.scroll_offset != 0 {
            self.state.scroll_offset = 0;
            self.state.mark_all_dirty();
        }
    }

    pub fn scrollback_len(&self) -> usize {
        self.state.scrollback.len()
    }

    pub fn take_osc52_clipboard(&mut self) -> Option<String> {
        self.state.pending_clipboard_b64.take()
    }

    pub fn take_pending_responses(&mut self) -> Vec<u8> {
        std::mem::take(&mut self.state.pending_responses)
    }

    pub fn cell(&self, row: usize, col: usize) -> Option<Cell> {
        self.state.active_grid().get(row)?.get(col).copied()
    }

    /// Exports a compact zero-JSON `i32` frame buffer for 120Hz native Canvas rendering:
    /// Header (6 ints): `[cols, rows, cursor_col, cursor_row, cursor_visible, alt_screen]`
    /// Followed by `cols * rows * 4` ints per cell: `[unicode_cp, fg_argb, bg_argb, flags]`.
    pub fn pack_render_frame_i32(&self) -> Vec<i32> {
        let cols = self.state.cols;
        let rows = self.state.rows;
        let scroll_off = if self.state.alt_screen {
            0
        } else {
            self.state.scroll_offset.min(self.state.scrollback.len())
        };
        let mut out = Vec::with_capacity(6 + cols * rows * 4);
        out.push(cols as i32);
        out.push(rows as i32);
        out.push(self.state.cursor_col as i32);
        out.push(self.state.cursor_row as i32);
        out.push(if self.state.cursor_visible && scroll_off == 0 {
            1
        } else {
            0
        });
        out.push(if self.state.alt_screen { 1 } else { 0 });

        let push_row = |out: &mut Vec<i32>, row: &[Cell]| {
            for c in 0..cols {
                let cell = row.get(c).copied().unwrap_or_default();
                let (fg, bg) = if cell.flags.contains(CellFlags::INVERSE) {
                    (cell.bg.to_argb_u32(), cell.fg.to_argb_u32())
                } else {
                    (cell.fg.to_argb_u32(), cell.bg.to_argb_u32())
                };
                out.push(cell.ch as u32 as i32);
                out.push(fg as i32);
                out.push(bg as i32);
                out.push(cell.flags.bits() as i32);
            }
        };

        if scroll_off == 0 {
            for row in self.state.active_grid() {
                push_row(&mut out, row);
            }
        } else {
            let sb_len = self.state.scrollback.len();
            let start_idx = sb_len.saturating_sub(scroll_off);
            for r in 0..rows {
                let virtual_idx = start_idx + r;
                if virtual_idx < sb_len {
                    push_row(&mut out, &self.state.scrollback[virtual_idx]);
                } else {
                    let grid_r = virtual_idx - sb_len;
                    if let Some(row) = self.state.grid.get(grid_r) {
                        push_row(&mut out, row);
                    } else {
                        push_row(&mut out, &[]);
                    }
                }
            }
        }
        out
    }

    pub fn take_snapshot(&mut self) -> TerminalSnapshot {
        let dirty_rows: Vec<usize> = self
            .state
            .dirty_rows
            .iter()
            .enumerate()
            .filter_map(|(i, &d)| if d { Some(i) } else { None })
            .collect();
        self.state.dirty_rows.fill(false);
        let lines = self
            .state
            .active_grid()
            .iter()
            .map(|row| {
                row.iter()
                    .filter(|c| !c.flags.contains(CellFlags::WIDE_CONT) && c.ch != '\0')
                    .map(|c| c.ch)
                    .collect::<String>()
                    .trim_end()
                    .to_string()
            })
            .collect();
        TerminalSnapshot {
            cols: self.state.cols,
            rows: self.state.rows,
            cursor_col: self.state.cursor_col,
            cursor_row: self.state.cursor_row,
            cursor_visible: self.state.cursor_visible,
            alt_screen: self.state.alt_screen,
            title: self.state.title.clone(),
            dirty_rows,
            lines,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_truecolor_alt_screen_and_osc52() {
        let mut term = TerminalEngine::new(40, 10);
        term.feed_bytes(b"\x1b]2;kestrel@debian\x07\x1b[38;2;56;189;248mHello Kestrel\r\n");
        let snap = term.take_snapshot();
        assert_eq!(snap.title, "kestrel@debian");
        assert_eq!(snap.lines[0], "Hello Kestrel");
        assert_eq!(
            term.cell(0, 0).unwrap().fg,
            RgbColor {
                r: 56,
                g: 189,
                b: 248
            }
        );

        term.feed_bytes(b"\x1b]52;c;aGVsbG8=\x07");
        assert_eq!(term.take_osc52_clipboard().as_deref(), Some("aGVsbG8="));

        term.feed_bytes(b"\x1b[?1049hVIM BUFFER");
        let alt = term.take_snapshot();
        assert!(alt.alt_screen);
        assert_eq!(alt.lines[0], "VIM BUFFER");

        term.feed_bytes(b"\x1b[?1049l");
        let back = term.take_snapshot();
        assert!(!back.alt_screen);
        assert_eq!(back.lines[0], "Hello Kestrel");
    }

    #[test]
    fn supports_nano_vim_scroll_regions_256color_and_packed_frame() {
        let mut term = TerminalEngine::new(30, 6);
        // Enter alt screen, draw nano-like inverse header on row 1, footer on row 6, scroll region rows 2..5
        term.feed_bytes(b"\x1b[?1049h\x1b[1;1H\x1b[7m GNU nano 8.4 \x1b[0m");
        term.feed_bytes(b"\x1b[6;1H\x1b[38;5;208m^X Exit\x1b[0m");
        term.feed_bytes(b"\x1b[2;5r\x1b[2;1HLine1\r\nLine2\r\nLine3\r\nLine4\r\nLine5");

        let snap = term.take_snapshot();
        assert!(snap.alt_screen);
        assert_eq!(snap.lines[0], " GNU nano 8.4");
        assert_eq!(snap.lines[1], "Line2"); // Line1 scrolled out inside region 2..5 without clobbering row 1!
        assert_eq!(snap.lines[4], "Line5");
        assert_eq!(snap.lines[5], "^X Exit");

        let packed = term.pack_render_frame_i32();
        assert_eq!(packed.len(), 6 + 30 * 6 * 4);
        assert_eq!(packed[0], 30);
        assert_eq!(packed[1], 6);
        assert_eq!(packed[5], 1); // alt_screen = true
    }

    #[test]
    fn handles_cjk_wide_characters_and_wrapping() {
        let mut term = TerminalEngine::new(10, 4);
        term.feed_bytes("你好a世界".as_bytes());
        let snap = term.take_snapshot();
        // '你'(0..2) '好'(2..4) 'a'(4) '世'(5..7) '界'(7..9) -> cursor at col 9
        assert_eq!(snap.lines[0], "你好a世界");
        assert_eq!(snap.cursor_col, 9);
        assert!(term.cell(0, 0).unwrap().flags.contains(CellFlags::WIDE));
        assert!(term
            .cell(0, 1)
            .unwrap()
            .flags
            .contains(CellFlags::WIDE_CONT));
        assert_eq!(term.cell(0, 4).unwrap().ch, 'a');
        assert!(term.cell(0, 5).unwrap().flags.contains(CellFlags::WIDE));

        // Next wide char '中' won't fit at col 9 (only 1 col left), so it must wrap to row 1 col 0
        term.feed_bytes("中".as_bytes());
        let snap2 = term.take_snapshot();
        assert_eq!(snap2.lines[1], "中");
        assert_eq!(snap2.cursor_row, 1);
        assert_eq!(snap2.cursor_col, 2);
    }

    #[test]
    fn handles_cnl_cpl_and_dsr_cursor_position_report() {
        let mut term = TerminalEngine::new(20, 6);
        term.feed_bytes(b"\x1b[2;5Hhello");
        // Cursor is now at row 2 (1-indexed), col 10 (1-indexed)
        term.feed_bytes(b"\x1b[6n");
        assert_eq!(term.take_pending_responses(), b"\x1b[2;10R");
        assert!(term.take_pending_responses().is_empty());

        // CSI 2E: move down 2 lines to col 0 (row 4, col 1 in 1-indexed)
        term.feed_bytes(b"\x1b[2E\x1b[6n");
        assert_eq!(term.take_pending_responses(), b"\x1b[4;1R");

        // CSI 1F: move up 1 line to col 0 (row 3, col 1 in 1-indexed)
        term.feed_bytes(b"\x1b[1F\x1b[6n");
        assert_eq!(term.take_pending_responses(), b"\x1b[3;1R");
    }
}
