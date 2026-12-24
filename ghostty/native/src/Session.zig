//! One terminal as the Kotlin GhosttyTerminalSession sees it: the VT
//! stream, its render state, and the effects the stream produced since
//! Kotlin last drained them.
const Session = @This();

const std = @import("std");
const builtin = @import("builtin");
const vt = @import("ghostty-vt");
const jni = @import("jni.zig");

const Handler = vt.TerminalStream.Handler;
const Effects = Handler.Effects;

/// Bits of `pending_events`; mirrored by `GhosttyVt.EVENT_*`.
pub const Event = struct {
    pub const bell: i32 = 1;
    pub const title: i32 = 1 << 1;
    pub const clipboard: i32 = 1 << 2;
    pub const pwd: i32 = 1 << 3;
    pub const notification: i32 = 1 << 4;
    pub const progress: i32 = 1 << 5;
    pub const colors: i32 = 1 << 6;
};

const max_pending_notifications = 16;
const kitty_image_storage_limit = 128 * 1024 * 1024;

pub const Notification = struct {
    title: []u8,
    body: []u8,
};

/// The I/O the terminal needs for Kitty graphics file transmission.
/// TinyIo has no NT implementation, so Windows uses the threaded Io.
const Io = if (builtin.os.tag == .windows) struct {
    threaded: std.Io.Threaded = .init_single_threaded,

    fn io(self: *@This()) std.Io {
        return self.threaded.io();
    }

    fn deinit(self: *@This()) void {
        self.threaded.deinit();
    }
} else struct {
    tiny: vt.TinyIo = .init,

    fn io(self: *@This()) std.Io {
        return self.tiny.io();
    }

    fn deinit(_: *@This()) void {}
};

alloc: std.mem.Allocator,
io: Io = .{},
terminal: vt.Terminal,
stream: vt.TerminalStream,
render: vt.RenderState = .empty,

cell_width_px: u32 = 0,
cell_height_px: u32 = 0,
mouse_button_down: bool = false,

/// Bytes the terminal wrote back to the pty during the current call.
pty_out: std.ArrayList(u8) = .empty,
pending_events: i32 = 0,
clipboard_text: ?[]u8 = null,
xtversion: []u8,
notifications: std.ArrayList(Notification) = .empty,
progress_state: i32 = 0,
progress_percent: i32 = -1,
color_scheme_dark: bool = true,
background: i32 = 0,
foreground: i32 = 0,
/// `terminal.compressionActivity()` when history compression last finished.
compressed_at_activity: ?u64 = null,
/// When the last step of history compression ran, on the monotonic clock.
compressed_at_ns: u64 = 0,
/// `render.imagePlacementsGeneration()` when the last frame was written.
placements_generation: ?u64 = null,

/// The scrollback of the snapshot this session was restored from, while it is
/// still arriving; null once it is all in, or once it failed to decode.
history: ?*History = null,
/// Whether the snapshot's scrollback failed to decode. The session keeps
/// the scrollback decoded before the failure.
history_failed: bool = false,

/// The session's GhosttyVtCallbacks, for clipboard reads the program
/// requests. `env` is only set while Kotlin is inside a call that can run
/// the stream.
callbacks: jni.Object,
env: ?*jni.Env = null,

pub const Options = struct {
    cols: u16,
    rows: u16,
    max_scrollback_lines: usize,
    xtversion: []const u8,
    terminfo_name: ?[]const u8,
    cursor_style: vt.CursorStyle,
    cursor_blink: bool,
    /// Whether grapheme clustering (mode 2027) is set initially and after a reset.
    grapheme_cluster: bool,
};

/// What a session restored from a snapshot takes from the host. The snapshot
/// brings the rest: size, screens, scrollback and its limits, colors, modes
/// and cursor defaults.
pub const RestoreOptions = struct {
    xtversion: []const u8,
    terminfo_name: ?[]const u8,
    /// The most scrollback the restored terminal keeps, in bytes, in place
    /// of the snapshot's own limit; null keeps the snapshot's. History pages
    /// arrive newest first, so the newest history is what stays.
    max_scrollback_bytes: ?usize = null,
};

/// A snapshot's records after READY, which bring its scrollback one page at
/// a time while the restored terminal is already live.
const History = struct {
    decoder: vt.snapshot.Decoder,
    /// What the decoder reads from: the unread part of `pending`, set before
    /// each step.
    reader: std.Io.Reader,
    /// Bytes from a record boundary on, which the decoder has not finished
    /// with yet.
    pending: std.ArrayList(u8) = .empty,
    /// How much of `pending` the decoder has read.
    consumed: usize = 0,
    /// Whether FINISH, the last record, is in `pending`.
    finish_arrived: bool = false,
};

/// A step of the decoder reads at most two HISTORY records, a PAGE and the
/// page's Kitty placements, and then the header of the record after them, so
/// it waits for this many records that are all there and the header after
/// them, or for the last record. It skips records with tags it does not know,
/// so only known ones count.
const history_records_ahead = 4;
const record_header_bytes = 10;
const finish_tag = 6;
/// The highest tag the decoder knows, the Kitty placements.
const last_known_tag = 10;
/// `StreamParser` passes on no record larger than this, only its header.
const max_record_bytes = 128 * 1024 * 1024;

pub fn create(alloc: std.mem.Allocator, callbacks: jni.Object, opts: Options) !*Session {
    if (opts.cols == 0 or opts.rows == 0) return error.InvalidValue;

    const self = try allocate(alloc, callbacks, opts.xtversion);
    errdefer self.free();

    self.terminal = try .init(self.io.io(), alloc, .{
        .cols = opts.cols,
        .rows = opts.rows,
        .max_scrollback_lines = opts.max_scrollback_lines,
        .kitty_image_storage_limit = kitty_image_storage_limit,
        .colors = .{
            .background = .init(.{ .r = 0, .g = 0, .b = 0 }),
            .foreground = .init(.{ .r = 0xFF, .g = 0xFF, .b = 0xFF }),
            .cursor = .unset,
            .palette = .default,
        },
        .default_cursor_style = opts.cursor_style,
        .default_cursor_blink = opts.cursor_blink,
        .default_modes = .{ .grapheme_cluster = opts.grapheme_cluster },
    });
    errdefer self.terminal.deinit(alloc);

    // The host decides whether its shell redraws prompts on resize; without
    // shell integration Ghostty must not assume it does (OSC 133;A;redraw=1
    // still opts in).
    self.terminal.flags.shell_redraws_prompt = .false;

    try self.initStream(opts.terminfo_name);
    return self;
}

/// Restores a session from the start of a libghostty-vt snapshot (GHOSTSNP),
/// which must reach at least its READY record. The terminal is complete for
/// use then. The scrollback in the rest of `snapshot`, and in what
/// `feedHistory` gets after it, is added as it arrives. Fails with a decode
/// error when this build cannot read the snapshot's format.
pub fn restore(alloc: std.mem.Allocator, callbacks: jni.Object, opts: RestoreOptions, snapshot: []const u8) !*Session {
    const self = try allocate(alloc, callbacks, opts.xtversion);
    errdefer self.free();

    const history = try alloc.create(History);
    errdefer alloc.destroy(history);
    history.* = .{ .decoder = undefined, .reader = .fixed(snapshot) };
    history.decoder = .init(&history.reader);
    var decoded = try history.decoder.ready(alloc, self.io.io(), .{
        .max_continuation_bytes = vt.apc.Protocol.maxDefaultBytes(),
        .compress_history = true,
    });
    defer decoded.deinit(alloc);
    self.terminal = decoded.toOwned();
    errdefer self.terminal.deinit(alloc);

    // The snapshot carries the encoder's settings. Apply this host's, as
    // `create` does.
    self.terminal.flags.shell_redraws_prompt = .false;
    self.terminal.setKittyGraphicsSizeLimit(alloc, kitty_image_storage_limit);
    // Set before the history pages come, which stop at the limit.
    if (opts.max_scrollback_bytes) |max| self.terminal.setScrollbackMaxBytes(max);

    try self.initStream(opts.terminfo_name);

    // The snapshot can end inside an escape sequence. Replaying the rest of it
    // puts the stream where the encoder's stream was, so the output that
    // follows the snapshot parses the same way.
    switch (decoded.continuation) {
        .ground => {},
        .bytes => |bytes| {
            self.stream.nextSlice(bytes);
            self.pty_out.clearRetainingCapacity();
        },
    }
    self.pending_events |= Event.title | Event.pwd | Event.colors;

    // The records after READY that came with it.
    history.pending.appendSlice(alloc, snapshot[history.reader.seek..]) catch {
        history.pending.deinit(alloc);
        alloc.destroy(history);
        self.history_failed = true;
        return self;
    };
    self.history = history;
    self.stepHistory();
    return self;
}

/// Room for `len` more bytes of the snapshot's records after READY, for the
/// caller to fill before it calls `stepHistory`. Null when no history is
/// restoring, or there is no memory for it.
pub fn historySpace(self: *Session, len: usize) ?[]u8 {
    const history = self.history orelse return null;
    return history.pending.addManyAsSlice(self.alloc, len) catch |err| {
        std.log.warn("failed to keep terminal history: {t}", .{err});
        self.endHistory(true);
        return null;
    };
}

/// Adds the history pages whose records are now complete. Bytes after FINISH
/// are ignored.
pub fn stepHistory(self: *Session) void {
    const history = self.history.?;
    while (true) {
        // Once FINISH is in, every record is, though the decoder may have read FINISH's header already.
        if (!history.finish_arrived) {
            const ahead = recordsAhead(history.pending.items, history.consumed);
            history.finish_arrived = ahead.finish;
            const enough = ahead.complete > history_records_ahead or
                (ahead.complete == history_records_ahead and ahead.header_after);
            if (!ahead.finish and !enough) break;
        }
        history.reader = .fixed(history.pending.items[history.consumed..]);
        const progress = history.decoder.next(self.alloc, &self.terminal) catch |err| {
            std.log.warn("failed to restore terminal history: {t}", .{err});
            self.endHistory(true);
            return;
        };
        history.consumed += history.reader.seek;
        // A step always reads; one that did not would come back to the same bytes.
        if (progress != null and history.reader.seek == 0) {
            self.endHistory(true);
            return;
        }
        if (progress == null) {
            self.endHistory(false);
            return;
        }
    }
    // Let go of the records the decoder is done with, once they are at least
    // as many bytes as the rest, so a large image is not moved again and again.
    const ahead = recordsAhead(history.pending.items, history.consumed);
    var need = ahead.need;
    if (ahead.start > 0 and ahead.start >= history.pending.items.len - ahead.start) {
        const items = history.pending.items;
        std.mem.copyForwards(u8, items[0 .. items.len - ahead.start], items[ahead.start..]);
        history.pending.shrinkRetainingCapacity(items.len - ahead.start);
        history.consumed -= ahead.start;
        need -= ahead.start;
    }
    // Room for the record that is still arriving, at once, so a large image is
    // not copied each time the buffer grows. Its room goes once the decoder has it.
    const keep = @max(history.pending.items.len, need);
    if (history.pending.capacity > 2 * keep + 1024 * 1024) {
        history.pending.shrinkAndFree(self.alloc, history.pending.items.len);
    }
    history.pending.ensureTotalCapacityPrecise(self.alloc, keep) catch {};
}

fn endHistory(self: *Session, failed: bool) void {
    const history = self.history orelse return;
    history.pending.deinit(self.alloc);
    self.alloc.destroy(history);
    self.history = null;
    self.history_failed = failed;
}

const Ahead = struct {
    /// Where the record that holds byte `consumed` starts.
    start: usize,
    /// Records that end after `consumed` and are all in `bytes`.
    complete: usize,
    /// Whether no record comes after them: FINISH is among them, or the next
    /// record is too large to come, so the decoder fails at it.
    finish: bool,
    /// Whether the header of the record after them is there, with a known tag.
    header_after: bool,
    /// Where the record that is not all there yet ends, or the end of `bytes`.
    need: usize,
};

/// Walks the records in `bytes`, which starts at a record boundary.
fn recordsAhead(bytes: []const u8, consumed: usize) Ahead {
    var result: Ahead = .{ .start = 0, .complete = 0, .finish = false, .header_after = false, .need = bytes.len };
    var at: usize = 0;
    while (at + record_header_bytes <= bytes.len) {
        const tag = std.mem.readInt(u16, bytes[at..][0..2], .little);
        const length = std.mem.readInt(u32, bytes[at + 2 ..][0..4], .little);
        const known = tag >= 1 and tag <= last_known_tag;
        if (length > max_record_bytes) {
            result.finish = true;
            break;
        }
        const end = at + record_header_bytes + @as(usize, length);
        if (end <= consumed) {
            result.start = end;
        } else if (end <= bytes.len) {
            if (known) result.complete += 1;
            if (tag == finish_tag) result.finish = true;
        }
        if (end > bytes.len) {
            result.header_after = known;
            result.need = end;
            break;
        }
        at = end;
    }
    return result;
}

/// A session without its terminal and stream, which the caller sets next.
fn allocate(alloc: std.mem.Allocator, callbacks: jni.Object, xtversion_: []const u8) !*Session {
    const self = try alloc.create(Session);
    errdefer alloc.destroy(self);

    const xtversion = try alloc.dupe(u8, xtversion_);
    self.* = .{
        .alloc = alloc,
        .terminal = undefined,
        .stream = undefined,
        .xtversion = xtversion,
        .callbacks = callbacks,
    };
    return self;
}

/// Undoes `allocate`.
fn free(self: *Session) void {
    const alloc = self.alloc;
    self.io.deinit();
    alloc.free(self.xtversion);
    alloc.destroy(self);
}

fn initStream(self: *Session, terminfo_name: ?[]const u8) !void {
    const alloc = self.alloc;
    var handler = self.terminal.vtHandler();
    handler.effects = .{
        .write_pty = &writePty,
        .bell = &bell,
        .desktop_notification = &desktopNotification,
        .drop = null,
        .drag = null,
        .color_scheme = &colorScheme,
        .device_attributes = &deviceAttributes,
        .enquiry = null,
        .size = &size,
        .title_changed = &titleChanged,
        .pwd_changed = &pwdChanged,
        .progress_report = &progressReport,
        .program_status = null,
        .semantic_prompt = null,
        .reset = &reset,
        .resize_window = null,
        .render_hold = null,
        .clipboard_write = &clipboardWrite,
        .clipboard_read = &clipboardRead,
        .xtversion = &xtversionReport,
    };
    if (terminfo_name) |name| {
        if (name.len > 0 and name.len <= Handler.max_terminfo_name_bytes) {
            handler.terminfo_name = try alloc.dupe(u8, name);
        }
    }
    self.stream = .init(.{ .allocator = alloc, .handler = handler });

    self.background = self.effectiveBackground();
    self.foreground = self.effectiveForeground();
}

/// 0 when the snapshot's scrollback is all in, 1 while more is to come, 2
/// when it failed to decode; mirrored by `GhosttyVt.HISTORY_*`.
pub fn historyState(self: *const Session) i32 {
    if (self.history != null) return 1;
    return if (self.history_failed) 2 else 0;
}

pub fn destroy(self: *Session) void {
    const alloc = self.alloc;
    self.endHistory(false);
    if (self.stream.handler.terminfo_name) |name| alloc.free(name);
    self.stream.deinit();
    self.render.deinit(alloc);
    self.terminal.deinit(alloc);
    self.io.deinit();
    self.pty_out.deinit(alloc);
    if (self.clipboard_text) |text| alloc.free(text);
    alloc.free(self.xtversion);
    for (self.notifications.items) |n| freeNotification(alloc, n);
    self.notifications.deinit(alloc);
    alloc.destroy(self);
}

pub fn freeNotification(alloc: std.mem.Allocator, n: Notification) void {
    alloc.free(n.title);
    alloc.free(n.body);
}

/// Feeds program output to the terminal. The pty response is left in
/// `pty_out`.
pub fn write(self: *Session, env: *jni.Env, data: []const u8) void {
    self.pty_out.clearRetainingCapacity();
    self.env = env;
    defer self.env = null;
    self.stream.nextSlice(data);
    self.compressHistory();

    // OSC 10 and 11 change the default colors without any effect callback
    // or dirty flag; diff the effective colors around each write to surface
    // a change as an event and to redraw every row in the new colors.
    const background = self.effectiveBackground();
    const foreground = self.effectiveForeground();
    if (background != self.background) self.pending_events |= Event.colors;
    if (background != self.background or foreground != self.foreground) {
        self.background = background;
        self.foreground = foreground;
        self.markDirty();
    }
}

/// Runs one bounded step of Ghostty's history compression while the terminal
/// reports work for it: new history, a moved viewport, or a resize, which
/// decompresses every page. Ghostty's renderer runs these steps on an idle
/// timer. The bridge has no timer, so they run with the output, at most one
/// every `compress_interval_ns`, so a flood of output does not compress a page
/// with each write, mostly ones the scrollback limit soon drops. History left
/// uncompressed stays so until output arrives.
fn compressHistory(self: *Session) void {
    const activity = self.terminal.compressionActivity();
    if (self.compressed_at_activity == activity) return;
    const now = monotonicNs();
    if (now -% self.compressed_at_ns < compress_interval_ns) return;
    self.compressed_at_ns = now;
    switch (self.terminal.compress(.incremental)) {
        .pending => {},
        .complete, .unsupported => self.compressed_at_activity = activity,
    }
}

const compress_interval_ns = 50 * std.time.ns_per_ms;

fn monotonicNs() u64 {
    var ts: std.c.timespec = undefined;
    if (std.c.clock_gettime(.MONOTONIC, &ts) != 0) return 0;
    return @as(u64, @intCast(ts.sec)) * std.time.ns_per_s + @as(u64, @intCast(ts.nsec));
}

pub fn resize(self: *Session, cols: u16, rows: u16, cell_width_px: u32, cell_height_px: u32) !void {
    self.cell_width_px = cell_width_px;
    self.cell_height_px = cell_height_px;
    try self.stream.handler.resize(.{
        .cols = cols,
        .rows = rows,
        .cell_size_px = .{ .width = cell_width_px, .height = cell_height_px },
    });
    self.markDirty();
}

/// ghostty's Screen.select does not mark the selected rows dirty, so
/// selection, theme and default color changes force a full redraw.
pub fn markDirty(self: *Session) void {
    self.render.dirty = .full;
}

pub fn effectiveBackground(self: *Session) i32 {
    const rgb = self.terminal.colors.background.get() orelse return 0;
    return argb(rgb);
}

pub fn effectiveForeground(self: *Session) i32 {
    const rgb = self.terminal.colors.foreground.get() orelse return 0;
    return argb(rgb);
}

pub fn argb(rgb: vt.color.RGB) i32 {
    return @bitCast(@as(u32, 0xFF000000) |
        (@as(u32, rgb.r) << 16) |
        (@as(u32, rgb.g) << 8) |
        rgb.b);
}

fn fromHandler(handler: *Handler) *Session {
    const stream: *vt.TerminalStream = @fieldParentPtr("handler", handler);
    return @alignCast(@fieldParentPtr("stream", stream));
}

fn EffectResult(comptime name: []const u8) type {
    const Fn = @typeInfo(@typeInfo(@FieldType(Effects, name)).optional.child).pointer.child;
    return @typeInfo(Fn).@"fn".return_type.?;
}

fn writePty(handler: *Handler, data: []const u8) void {
    const self = fromHandler(handler);
    self.pty_out.appendSlice(self.alloc, data) catch
        std.log.warn("dropping {d} bytes of pty response: out of memory", .{data.len});
}

fn bell(handler: *Handler) void {
    fromHandler(handler).pending_events |= Event.bell;
}

fn titleChanged(handler: *Handler) void {
    fromHandler(handler).pending_events |= Event.title;
}

fn reset(handler: *Handler) void {
    // RIS clears these values without calling their individual effects.
    fromHandler(handler).pending_events |= Event.title | Event.pwd;
}

fn pwdChanged(handler: *Handler) void {
    fromHandler(handler).pending_events |= Event.pwd;
}

fn desktopNotification(handler: *Handler, notification: vt.StreamAction.ShowDesktopNotification) void {
    const self = fromHandler(handler);
    if (self.notifications.items.len >= max_pending_notifications) return;
    const title = self.alloc.dupe(u8, notification.title) catch return;
    const body = self.alloc.dupe(u8, notification.body) catch {
        self.alloc.free(title);
        return;
    };
    self.notifications.append(self.alloc, .{ .title = title, .body = body }) catch {
        freeNotification(self.alloc, .{ .title = title, .body = body });
        return;
    };
    self.pending_events |= Event.notification;
}

fn progressReport(handler: *Handler, report: vt.osc.Command.ProgressReport) void {
    const self = fromHandler(handler);
    self.progress_state = @intFromEnum(report.state);
    self.progress_percent = if (report.progress) |p| p else -1;
    self.pending_events |= Event.progress;
}

fn colorScheme(handler: *Handler) EffectResult("color_scheme") {
    return if (fromHandler(handler).color_scheme_dark) .dark else .light;
}

// The attributes ghostty itself reports (termio/stream_handler.zig): DA1
// "CSI ? 62 ; 22 c", DA2 "CSI > 1 ; 10 ; 0 c".
fn deviceAttributes(_: *Handler) EffectResult("device_attributes") {
    return .{ .secondary = .{ .firmware_version = 10 } };
}

fn size(handler: *Handler) EffectResult("size") {
    const self = fromHandler(handler);
    if (self.cell_width_px == 0 or self.cell_height_px == 0) return null;
    return .{
        .rows = self.terminal.rows,
        .columns = self.terminal.cols,
        .cell_width = self.cell_width_px,
        .cell_height = self.cell_height_px,
    };
}

fn xtversionReport(handler: *Handler) []const u8 {
    return fromHandler(handler).xtversion;
}

fn clipboardWrite(handler: *Handler, write_: vt.clipboard.Write) void {
    const self = fromHandler(handler);
    if (write_.location != .standard) return write_.reply(.unsupported);

    const text: []const u8 = if (write_.contents.len == 0) "" else for (write_.contents) |content| {
        if (vt.clipboard.isTextMime(content.mime)) break content.data;
    } else return write_.reply(.unsupported);

    const copy = self.alloc.dupe(u8, text) catch return write_.reply(.io_error);
    if (self.clipboard_text) |old| self.alloc.free(old);
    self.clipboard_text = copy;
    self.pending_events |= Event.clipboard;
    write_.reply(.{ .success = .{} });
}

/// Reads go up to Kotlin, which owns the system clipboard and asks the user
/// before a program may read it.
fn clipboardRead(handler: *Handler, read: vt.clipboard.Read) void {
    const self = fromHandler(handler);
    const env = self.env orelse return read.reply(.denied);
    const methods = callback_methods orelse return read.reply(.denied);
    if (self.callbacks == null) return read.reply(.denied);

    const text_mime: ?[]const u8 = for (read.mimes) |mime| {
        if (vt.clipboard.isTextMime(mime)) break mime;
    } else null;

    const available: []const []const u8 = available: {
        if (!read.list) break :available &.{};
        const has_text = env.call("CallBooleanMethodA", .{ self.callbacks, methods.clipboard_has_text, null });
        if (env.clearException() or has_text == 0) break :available &.{};
        break :available &.{"text/plain"};
    };

    const mime = text_mime orelse return read.reply(.{ .success = .{ .available = available } });

    const args = [_]jni.Value{.{ .z = @intFromBool(read.granted) }};
    const data: jni.ByteArray = @ptrCast(env.call("CallObjectMethodA", .{ self.callbacks, methods.read_clipboard_for_program, &args }));
    if (env.clearException() or data == null) return read.reply(.denied);
    defer env.call("DeleteLocalRef", .{data});

    const text = env.byteArrayAlloc(self.alloc, data) catch return read.reply(.io_error);
    defer self.alloc.free(text);
    const contents = [_]vt.clipboard.Content{.{ .mime = mime, .data = text }};
    read.reply(.{ .success = .{
        .contents = if (text.len > 0) &contents else &.{},
        .available = available,
        .remember = true,
    } });
}

/// Methods on GhosttyVtCallbacks the clipboard read effect calls,
/// resolved once in JNI_OnLoad.
pub const CallbackMethods = struct {
    clipboard_has_text: jni.MethodId,
    read_clipboard_for_program: jni.MethodId,
};

pub var callback_methods: ?CallbackMethods = null;
