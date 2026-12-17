//! Serializes the render state into the direct ByteBuffer that the Kotlin
//! renderer reads. Every record is little-endian, matching the buffer's
//! ByteOrder.LITTLE_ENDIAN.
//!
//! Layout: a `Header`, then `Header.row_count` rows. Each row is a
//! `RowHeader`, `cols` `Cell` records, `RowHeader.text_units` UTF-16 code
//! units of cell text, and padding to a 4-byte boundary. Only dirty rows
//! are written unless `Header.dirty` is full.
//!
//! Besides the viewport, the render state reads up to `overscan_rows` rows
//! above and below it (Ghostty's overscan), so the renderer can draw the
//! grid part of a row away from its resting place while it scrolls. Their
//! rows have the indexes -1 and `rows`.
const std = @import("std");
const builtin = @import("builtin");
const vt = @import("ghostty-vt");
const Session = @import("Session.zig");

comptime {
    // Records are copied in native byte order.
    std.debug.assert(builtin.cpu.arch.endian() == .little);
}

pub const version: i32 = 4;

/// Returned instead of a row count when the snapshot could not be taken.
pub const failed: i32 = -1;
pub const kitty_placements_dirty_bit: i32 = 1 << 8;

/// The rows read above and below the viewport, when they exist; mirrored by
/// `GhosttyRenderState.OVERSCAN_ROWS`.
pub const overscan_rows = 1;

pub const Header = extern struct {
    version: i32 = version,
    dirty: i32,
    cols: i32,
    rows: i32,
    background: i32,
    foreground: i32,
    cursor_x: i32,
    cursor_y: i32,
    cursor_style: i32,
    cursor_visible: i32,
    row_count: i32 = 0,
    cursor_blinking: i32,
    cursor_color: i32,
    truncated: i32 = 0,
    password_input: i32,
    /// How many rows above and below the viewport the snapshot has.
    rows_above: i32,
    rows_below: i32,
};

pub const RowHeader = extern struct {
    index: i32,
    selection_start: i32,
    selection_end: i32,
    text_units: i32,
    flags: i32,

    /// The row continues the row above, which the terminal soft-wrapped into it.
    pub const continues: i32 = 1 << 0;
};

pub const Cell = extern struct {
    fg: i32 = 0,
    bg: i32 = 0,
    text_start: u16 = 0,
    text_len: u16 = 0,
    flags: u16 = Flags.fg_default | Flags.bg_none,
    underline: u16 = 0,
};

comptime {
    std.debug.assert(@sizeOf(Header) == 68);
    std.debug.assert(@sizeOf(RowHeader) == 20);
    std.debug.assert(@sizeOf(Cell) == 16);
}

pub const Flags = struct {
    pub const bold: u16 = 1 << 0;
    pub const italic: u16 = 1 << 1;
    pub const faint: u16 = 1 << 2;
    pub const underline: u16 = 1 << 3;
    pub const strikethrough: u16 = 1 << 4;
    pub const inverse: u16 = 1 << 5;
    pub const invisible: u16 = 1 << 6;
    pub const wide: u16 = 1 << 7;
    pub const spacer: u16 = 1 << 8;
    pub const fg_default: u16 = 1 << 9;
    pub const bg_none: u16 = 1 << 10;
};

/// Text beyond this many UTF-16 units per cell is dropped.
const max_cell_text_units = 32;

/// The codepoint Kitty unicode placeholders use; their images are drawn
/// from the placement list instead.
const kitty_placeholder: u21 = 0x10EEEE;

/// Writes the snapshot into `buf` and returns the number of rows written,
/// or `failed`. Deferring frames during synchronized output is up to the
/// caller.
pub fn write(session: *Session, buf: []u8) i32 {
    if (buf.len < @sizeOf(Header)) return failed;
    const state = &session.render;
    // The same request each time, so the rows keep their place in row_data.
    state.overscan_request = .{ .above = overscan_rows, .below = overscan_rows };
    state.update(session.alloc, &session.terminal) catch return failed;

    const cursor = cursorCell(session);
    // Changes whenever the update changed the image placements.
    const placements_generation = state.imagePlacementsGeneration();
    var header: Header = .{
        .dirty = @intFromEnum(state.dirty) | if (session.placements_generation != placements_generation)
            kitty_placements_dirty_bit
        else
            0,
        .cols = state.cols,
        .rows = state.rows,
        .background = Session.argb(state.colors.background),
        .foreground = Session.argb(state.colors.foreground),
        .cursor_x = cursor.x,
        .cursor_y = cursor.y,
        .cursor_style = @intFromEnum(state.cursor.visual_style),
        .cursor_visible = @intFromBool(state.cursor.visible),
        .cursor_blinking = @intFromBool(state.cursor.blinking),
        .cursor_color = if (state.colors.cursor) |c| Session.argb(c) else 0,
        .password_input = @intFromBool(state.cursor.password_input),
        .rows_above = state.overscan.above,
        .rows_below = state.overscan.below,
    };
    defer @memcpy(buf[0..@sizeOf(Header)], std.mem.asBytes(&header));
    session.placements_generation = placements_generation;
    if (state.dirty == .false) return 0;

    var writer: RowWriter = .{ .buf = buf, .offset = @sizeOf(Header), .cols = state.cols };
    // Entries of row_data outside this range hold no row from the last update.
    const range = state.rowDataRange();
    const rows = state.row_data.slice();
    for (
        rows.items(.dirty)[range.start..range.end],
        rows.items(.raw)[range.start..range.end],
        rows.items(.selection)[range.start..range.end],
        rows.items(.cells)[range.start..range.end],
        range.start..,
    ) |dirty, raw, selection, cells, i| {
        if (state.dirty != .full and !dirty) continue;
        writer.row(@intCast(state.viewportY(i)), raw, selection, cells.slice(), &state.colors.palette) catch {
            header.truncated = 1;
            break;
        };
        header.row_count += 1;
    }

    // A truncated frame leaves the state dirty so the retry with a larger
    // buffer redraws every row it missed.
    if (header.truncated == 0) state.clean();
    return header.row_count;
}

/// The cursor's cell in the viewport, or on the row read below it, where
/// the render state does not report it; -1, -1 when it is in neither. The
/// cursor is in the active area, which the viewport never goes below, so it
/// is never on the row above.
fn cursorCell(session: *Session) struct { x: i32, y: i32 } {
    const state = &session.render;
    if (state.cursor.viewport) |vp| return .{ .x = vp.x, .y = vp.y };
    if (state.overscan.below > 0) {
        const pin = state.row_data.items(.pin)[state.viewportStart() + state.rows];
        const cursor = session.terminal.screens.active.cursor.page_pin;
        if (pin.node == cursor.node and pin.y == cursor.y) {
            return .{ .x = state.cursor.active.x, .y = state.rows };
        }
    }
    return .{ .x = -1, .y = -1 };
}

const RowWriter = struct {
    buf: []u8,
    offset: usize,
    cols: u16,

    const Error = error{OutOfSpace};

    fn row(
        self: *RowWriter,
        index: i32,
        raw_row: vt.page.Row,
        selection: ?[2]u16,
        cells: std.MultiArrayList(vt.RenderState.Cell).Slice,
        palette: *const vt.color.Palette,
    ) Error!void {
        const row_offset = self.offset;
        const cells_offset = row_offset + @sizeOf(RowHeader);
        const text_offset = cells_offset + @as(usize, self.cols) * @sizeOf(Cell);
        if (text_offset > self.buf.len) return error.OutOfSpace;

        var text: TextWriter = .{ .buf = self.buf[text_offset..] };
        const raws = cells.items(.raw);
        const graphemes = cells.items(.grapheme);
        const styles = cells.items(.style);
        for (0..self.cols) |x| {
            const record: Cell = if (x < raws.len)
                cell(raws[x], graphemes[x], styles[x], palette, &text)
            else
                .{};
            const dest = cells_offset + x * @sizeOf(Cell);
            @memcpy(self.buf[dest..][0..@sizeOf(Cell)], std.mem.asBytes(&record));
        }
        if (text.exhausted) return error.OutOfSpace;

        var end = text_offset + text.units * 2;
        if (end % 4 != 0) {
            if (end + 2 > self.buf.len) return error.OutOfSpace;
            @memset(self.buf[end..][0..2], 0);
            end += 2;
        }

        const header: RowHeader = .{
            .index = index,
            .selection_start = if (selection) |s| s[0] else -1,
            .selection_end = if (selection) |s| s[1] else -1,
            .text_units = @intCast(text.units),
            .flags = if (raw_row.wrap_continuation) RowHeader.continues else 0,
        };
        @memcpy(self.buf[row_offset..][0..@sizeOf(RowHeader)], std.mem.asBytes(&header));
        self.offset = end;
    }
};

const TextWriter = struct {
    buf: []u8,
    units: usize = 0,
    /// Text did not fit the buffer, as opposed to a cell reaching its limit.
    exhausted: bool = false,

    /// Appends `cp` as UTF-16 if it fits both the buffer and `limit`
    /// units from `start`.
    fn append(self: *TextWriter, cp: u21, start: usize, limit: usize) bool {
        var pair: [2]u16 = undefined;
        const len: usize = if (cp < 0x10000) len: {
            pair[0] = @intCast(cp);
            break :len 1;
        } else len: {
            const v = cp - 0x10000;
            pair[0] = @intCast(0xD800 + (v >> 10));
            pair[1] = @intCast(0xDC00 + (v & 0x3FF));
            break :len 2;
        };
        if (self.units + len - start > limit) return false;
        if ((self.units + len) * 2 > self.buf.len) {
            self.exhausted = true;
            return false;
        }
        @memcpy(self.buf[self.units * 2 ..][0 .. len * 2], std.mem.sliceAsBytes(pair[0..len]));
        self.units += len;
        return true;
    }
};

fn cell(
    raw: vt.Cell,
    grapheme: []const u21,
    style: vt.Style,
    palette: *const vt.color.Palette,
    text: *TextWriter,
) Cell {
    var record: Cell = .{ .flags = 0, .text_start = @intCast(text.units) };
    switch (raw.wide) {
        .narrow => {},
        .wide => record.flags |= Flags.wide,
        .spacer_tail, .spacer_head => record.flags |= Flags.spacer,
    }

    var fg_color: vt.Style.Color = .none;
    var bg_color: vt.Style.Color = .none;
    if (raw.hasStyling()) {
        const f = style.flags;
        if (f.bold or f.blink) record.flags |= Flags.bold;
        if (f.italic) record.flags |= Flags.italic;
        if (f.faint) record.flags |= Flags.faint;
        if (f.underline != .none) {
            record.flags |= Flags.underline;
            record.underline = @intFromEnum(f.underline);
        }
        if (f.strikethrough) record.flags |= Flags.strikethrough;
        if (f.inverse) record.flags |= Flags.inverse;
        if (f.invisible) record.flags |= Flags.invisible;
        fg_color = style.fg_color;
        bg_color = style.bg_color;
        // Bold text in one of the 8 base colors uses its bright variant.
        if (f.bold) switch (fg_color.value()) {
            .palette => |i| if (i < 8) {
                fg_color = .palette(i + 8);
            },
            else => {},
        };
    }
    // Background-only cells carry their color in the cell content.
    switch (raw.content_tag) {
        .bg_color_palette => bg_color = .palette(raw.content.color_palette.data),
        .bg_color_rgb => {
            const rgb = raw.content.color_rgb;
            bg_color = .rgb(.{ .r = rgb.r, .g = rgb.g, .b = rgb.b });
        },
        .codepoint, .codepoint_grapheme => {},
    }

    if (resolve(fg_color, palette)) |c| record.fg = c else record.flags |= Flags.fg_default;
    if (resolve(bg_color, palette)) |c| record.bg = c else record.flags |= Flags.bg_none;

    if (record.flags & Flags.spacer == 0 and raw.hasText()) text: {
        const first = raw.codepoint();
        if (first == kitty_placeholder) break :text;
        const start = text.units;
        if (!text.append(first, start, max_cell_text_units)) break :text;
        if (raw.hasGrapheme()) for (grapheme) |cp| {
            if (!text.append(cp, start, max_cell_text_units)) break;
        };
    }
    record.text_len = @intCast(text.units - record.text_start);
    return record;
}

fn resolve(color: vt.Style.Color, palette: *const vt.color.Palette) ?i32 {
    return switch (color.value()) {
        .none => null,
        .palette => |i| Session.argb(palette[i]),
        .rgb => |rgb| Session.argb(rgb),
    };
}
