//! Kitty graphics placements and image pixels for the renderer.
const std = @import("std");
const Session = @import("Session.zig");

/// One visible placement, flattened into `GhosttyVt.KITTY_PLACEMENT_LONGS`
/// longs in field order.
pub const Placement = extern struct {
    image_id: i64,
    image_generation: i64,
    viewport_col: i64,
    viewport_row: i64,
    offset_x: i64,
    offset_y: i64,
    dest_width: i64,
    dest_height: i64,
    source_x: i64,
    source_y: i64,
    source_width: i64,
    source_height: i64,
    z: i64,
    /// The size of the whole image in pixels, 0 by 0 when the image is gone.
    image_width: i64,
    image_height: i64,

    pub const longs = @sizeOf(Placement) / @sizeOf(i64);
};

/// Images larger than this are not handed to the renderer, which keeps at
/// most this many pixels of images (`KittyImageCache.MAX_PIXELS`).
const max_image_pixels = 16 * 1024 * 1024;

/// Collects the placements the render state found in the rows the last
/// snapshot read (the viewport and the rows around it), ordered by z. A
/// placement that is only partly in those rows has its full size, so its
/// cell can be outside them. Call this after a snapshot.
pub fn placements(session: *Session, alloc: std.mem.Allocator) ![]Placement {
    var list: std.ArrayList(Placement) = .empty;
    errdefer list.deinit(alloc);

    const storage = &session.terminal.screens.active.kitty_images;
    var it = session.render.imagePlacementIterator();
    while (it.next()) |p| {
        const image = storage.images.getPtr(p.image_id);
        try list.append(alloc, .{
            .image_id = p.image_id,
            .image_generation = @intCast(p.image_generation),
            .viewport_col = p.x,
            .viewport_row = p.y,
            .offset_x = p.offset_x,
            .offset_y = p.offset_y,
            .dest_width = p.width,
            .dest_height = p.height,
            .source_x = p.source_x,
            .source_y = p.source_y,
            .source_width = p.source_width,
            .source_height = p.source_height,
            .z = p.z,
            .image_width = if (image) |i| i.width else 0,
            .image_height = if (image) |i| i.height else 0,
        });
    }

    std.mem.sortUnstable(Placement, list.items, {}, struct {
        fn lessThan(_: void, a: Placement, b: Placement) bool {
            if (a.z != b.z) return a.z < b.z;
            return a.image_id < b.image_id;
        }
    }.lessThan);
    return list.toOwnedSlice(alloc);
}

/// The pixels of an image's current frame, in the image's own format.
pub const Frame = struct {
    width: u32,
    height: u32,
    /// Bytes per pixel: gray, gray and alpha, RGB or RGBA.
    bpp: usize,
    data: []const u8,

    pub fn pixelCount(self: Frame) usize {
        return @as(usize, self.width) * self.height;
    }

    /// Writes the ARGB values of the pixels from `first` on into `out`.
    pub fn argb(self: Frame, first: usize, out: []i32) void {
        for (out, first..) |*dest, i| {
            const px = self.data[i * self.bpp ..][0..self.bpp];
            const r: u32, const g: u32, const b: u32, const a: u32 = switch (self.bpp) {
                1 => .{ px[0], px[0], px[0], 0xFF },
                2 => .{ px[0], px[0], px[0], px[1] },
                3 => .{ px[0], px[1], px[2], 0xFF },
                else => .{ px[0], px[1], px[2], px[3] },
            };
            dest.* = @bitCast(a << 24 | r << 16 | g << 8 | b);
        }
    }
};

/// The current frame of an image, or null when the image is gone, its
/// generation is no longer `generation`, its pixels have not all arrived,
/// or it is larger than the renderer takes. The frame is valid until the
/// terminal changes.
pub fn frame(session: *Session, image_id: u32, generation: u64) ?Frame {
    const storage = &session.terminal.screens.active.kitty_images;
    const image = storage.images.getPtr(image_id) orelse return null;
    if (image.generation != generation) return null;
    const data = image.renderData().bytes() orelse return null;
    const bpp: usize = switch (image.format) {
        .gray => 1,
        .gray_alpha => 2,
        .rgb => 3,
        .rgba => 4,
        else => return null,
    };
    const result: Frame = .{ .width = image.width, .height = image.height, .bpp = bpp, .data = data };
    const count = result.pixelCount();
    if (count == 0 or count > max_image_pixels or data.len < count * bpp) return null;
    return result;
}
