use rustc_hash::FxHashMap;
use skia_safe::{self as skia, IRect, Rect};

use crate::shapes::Shape;
use crate::state::ShapesPoolRef;
use crate::tiles::{self, Tile};
use crate::uuid::Uuid;

const TILE_PX: i32 = tiles::TILE_SIZE as i32;

/// At a fractional pan the tile is composed with linear sampling, which reads
/// one pixel past its edges.
const APRON_PX: i32 = 1;

/// The cached tiles as they were when an interactive transform started.
///
/// Holding `atlas` costs no texture copy as long as nothing draws on the tile
/// atlas. An interactive transform evicts tiles but does not draw new ones
/// there, so the slots keep their pixels until the gesture ends.
pub struct FrozenTiles {
    pub atlas: skia::Image,
    pub sampling: skia::SamplingOptions,
    pub scale: f32,
    /// Where the content of each tile is inside `atlas`.
    pub slots: FxHashMap<Tile, Rect>,
}

/// A visible top-level shape that shares its pixels with no other one.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct DragCrop {
    pub doc_bounds: Rect,
    pub selrect: Rect,
}

/// Lets a drag draw top-level shapes from cached tiles instead of rendering
/// them. It lives as long as the gesture.
pub struct DragCrops {
    tiles: FrozenTiles,
    shapes: FxHashMap<Uuid, DragCrop>,
}

impl DragCrops {
    /// Call it before the gesture sets any modifier.
    pub fn new(tree: ShapesPoolRef, viewport: Rect, tiles: FrozenTiles) -> Self {
        Self {
            tiles,
            shapes: collect_crops(tree, viewport),
        }
    }

    pub fn get(&self, id: &Uuid) -> Option<&DragCrop> {
        self.shapes.get(id)
    }

    /// Draws the part of `shape` that falls in `tile`, at the place the drag
    /// moved it to. `tile_origin` is the top-left corner of `tile` on `canvas`,
    /// whose matrix must be the identity.
    ///
    /// Returns false, and draws nothing, when the shape has no crop or a tile
    /// it needs was not cached.
    pub fn draw(
        &self,
        canvas: &skia::Canvas,
        shape: &Shape,
        tile: Tile,
        tile_origin: skia::Point,
        scale: f32,
    ) -> bool {
        let Some(crop) = self.get(&shape.id) else {
            return false;
        };
        if scale != self.tiles.scale {
            return false;
        }

        // Whole pixels, so that a move does not resample the tiles.
        let offset = skia::IVector::new(
            ((shape.selrect.left - crop.selrect.left) * scale).round() as i32,
            ((shape.selrect.top - crop.selrect.top) * scale).round() as i32,
        );
        let bounds = pixel_bounds(crop.doc_bounds, scale);
        let before_move = tile_irect(tile).with_offset((-offset.x, -offset.y));
        let is_cached = |tile: &Tile| self.tiles.slots.contains_key(tile);
        if IRect::intersect(&bounds, &before_move)
            .is_some_and(|needed| !tiles_covering(needed).all(|tile| is_cached(&tile)))
        {
            return false;
        }
        let Some(source) =
            IRect::intersect(&bounds, &before_move.with_outset((APRON_PX, APRON_PX)))
        else {
            return true;
        };

        let to_canvas = skia::Vector::new(
            tile_origin.x + (offset.x - tile.x() * TILE_PX) as f32,
            tile_origin.y + (offset.y - tile.y() * TILE_PX) as f32,
        );

        canvas.save();
        canvas.clip_rect(Rect::from(source).with_offset(to_canvas), None, false);
        for source_tile in tiles_covering(source) {
            let Some(slot) = self.tiles.slots.get(&source_tile) else {
                continue;
            };
            let dst = Rect::from(tile_irect(source_tile)).with_offset(to_canvas);
            canvas.draw_image_rect_with_sampling_options(
                &self.tiles.atlas,
                Some((slot, skia::canvas::SrcRectConstraint::Fast)),
                dst,
                self.tiles.sampling,
                &skia::Paint::default(),
            );
        }
        canvas.restore();
        true
    }
}

fn tile_irect(tile: Tile) -> IRect {
    IRect::from_xywh(tile.x() * TILE_PX, tile.y() * TILE_PX, TILE_PX, TILE_PX)
}

fn pixel_bounds(doc_bounds: Rect, scale: f32) -> IRect {
    IRect::new(
        (doc_bounds.left * scale).floor() as i32,
        (doc_bounds.top * scale).floor() as i32,
        (doc_bounds.right * scale).ceil() as i32,
        (doc_bounds.bottom * scale).ceil() as i32,
    )
}

fn tiles_covering(irect: IRect) -> impl Iterator<Item = Tile> {
    let columns = irect.left.div_euclid(TILE_PX)..=(irect.right - 1).div_euclid(TILE_PX);
    let rows = irect.top.div_euclid(TILE_PX)..=(irect.bottom - 1).div_euclid(TILE_PX);
    rows.flat_map(move |y| columns.clone().map(move |x| Tile(x, y)))
}

/// Any overlap excludes both shapes, so the pixels under the bounds of the
/// rest belong to that shape alone.
fn collect_crops(tree: ShapesPoolRef, viewport: Rect) -> FxHashMap<Uuid, DragCrop> {
    let Some(root) = tree.get(&Uuid::nil()) else {
        return FxHashMap::default();
    };

    let mut crops: Vec<(Uuid, DragCrop)> = root
        .children_ids_iter(false)
        .filter_map(|id| tree.get(id))
        .filter(|shape| !shape.hidden)
        .map(|shape| {
            let crop = DragCrop {
                doc_bounds: shape.extrect(tree, 1.0),
                selrect: shape.selrect(),
            };
            (shape.id, crop)
        })
        .filter(|(_, crop)| {
            crop.doc_bounds.intersects(viewport) && crop.selrect.intersects(viewport)
        })
        .collect();

    // Sort by left edge so the inner loop can break early once no further
    // x-overlap is possible, reducing comparisons from O(N²) to O(N log N)
    // in typical layouts where shapes are spread out.
    crops.sort_unstable_by(|(_, a), (_, b)| a.doc_bounds.left.total_cmp(&b.doc_bounds.left));
    let n = crops.len();
    let mut is_overlapping = vec![false; n];
    for i in 0..n {
        let bounds = crops[i].1.doc_bounds;
        for j in (i + 1)..n {
            let other = crops[j].1.doc_bounds;
            if other.left >= bounds.right {
                break;
            }
            if is_overlapping[i] && is_overlapping[j] {
                continue;
            }
            if bounds.intersects(other) {
                is_overlapping[i] = true;
                is_overlapping[j] = true;
            }
        }
    }

    crops
        .into_iter()
        .zip(is_overlapping)
        .filter_map(|(crop, overlapping)| (!overlapping).then_some(crop))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shapes::{Rect as RectType, Type};
    use crate::state::ShapesPool;

    const RED: skia::Color = skia::Color::RED;
    const BLUE: skia::Color = skia::Color::BLUE;
    const MARGIN: i32 = 4;

    /// A page with one rect per entry, as `(left, top, right, bottom)`.
    fn page_with_rects(rects: &[(f32, f32, f32, f32)]) -> (ShapesPool, Vec<Uuid>) {
        let mut pool = ShapesPool::new();
        pool.initialize(rects.len() + 1);
        pool.add_shape(Uuid::nil());
        let mut ids = Vec::new();
        for (left, top, right, bottom) in rects {
            let id = Uuid::new_v4();
            let shape = pool.add_shape(id);
            shape.set_shape_type(Type::Rect(RectType::default()));
            shape.set_selrect(*left, *top, *right, *bottom);
            shape.set_parent(Uuid::nil());
            pool.get_mut(&Uuid::nil()).expect("root").add_child(id);
            ids.push(id);
        }
        (pool, ids)
    }

    fn has_crop(pool: &ShapesPool, ids: &[Uuid]) -> Vec<bool> {
        let crops = collect_crops(pool, Rect::from_wh(1000.0, 1000.0));
        ids.iter().map(|id| crops.contains_key(id)).collect()
    }

    #[test]
    fn overlapping_shapes_have_no_crop() {
        let (pool, ids) = page_with_rects(&[
            (0.0, 0.0, 100.0, 100.0),
            (50.0, 50.0, 150.0, 150.0),
            (300.0, 0.0, 400.0, 100.0),
        ]);

        assert_eq!(has_crop(&pool, &ids), [false, false, true]);
    }

    #[test]
    fn hidden_shapes_have_no_crop_and_do_not_exclude_others() {
        let (mut pool, ids) =
            page_with_rects(&[(0.0, 0.0, 100.0, 100.0), (50.0, 50.0, 150.0, 150.0)]);
        pool.get_mut(&ids[0]).expect("shape").set_hidden(true);

        assert_eq!(has_crop(&pool, &ids), [false, true]);
    }

    #[test]
    fn only_shapes_in_view_have_a_crop() {
        let (pool, ids) =
            page_with_rects(&[(2000.0, 0.0, 2100.0, 100.0), (900.0, 900.0, 1100.0, 1100.0)]);

        assert_eq!(has_crop(&pool, &ids), [false, true]);
    }

    /// Tile (0, 0) is red, tile (1, 0) is blue and no other tile is cached.
    fn two_tiles(tree: ShapesPoolRef) -> DragCrops {
        let mut atlas = skia::surfaces::raster_n32_premul((2 * TILE_PX, TILE_PX)).expect("atlas");
        let mut slots = FxHashMap::default();
        for (x, color) in [(0, RED), (1, BLUE)] {
            let slot = Rect::from(tile_irect(Tile(x, 0)));
            let mut paint = skia::Paint::default();
            paint.set_color(color);
            atlas.canvas().draw_rect(slot, &paint);
            slots.insert(Tile(x, 0), slot);
        }
        let tiles = FrozenTiles {
            atlas: atlas.image_snapshot(),
            sampling: skia::SamplingOptions::default(),
            scale: 1.0,
            slots,
        };
        DragCrops::new(tree, Rect::from_wh(1000.0, 1000.0), tiles)
    }

    /// Moves a rect by `delta`, draws it into tile (0, 0) and reads the pixels
    /// at `points`.
    fn draw_in_first_tile(
        (left, top, right, bottom): (f32, f32, f32, f32),
        delta: (f32, f32),
        scale: f32,
        points: &[(i32, i32)],
    ) -> (bool, Vec<skia::Color>) {
        let (mut pool, ids) = page_with_rects(&[(left, top, right, bottom)]);
        let crops = two_tiles(&pool);
        let shape = pool.get_mut(&ids[0]).expect("shape");
        shape.set_selrect(
            left + delta.0,
            top + delta.1,
            right + delta.0,
            bottom + delta.1,
        );

        let size = TILE_PX + 2 * MARGIN;
        let mut surface = skia::surfaces::raster_n32_premul((size, size)).expect("surface");
        surface.canvas().clear(skia::Color::WHITE);
        let drawn = crops.draw(
            surface.canvas(),
            shape,
            Tile(0, 0),
            skia::Point::new(MARGIN as f32, MARGIN as f32),
            scale,
        );
        let pixmap = surface.peek_pixels().expect("pixels");
        let colors = points
            .iter()
            .map(|(x, y)| pixmap.get_color((x + MARGIN, y + MARGIN)))
            .collect();
        (drawn, colors)
    }

    #[test]
    fn draws_a_moved_crop_across_a_tile_edge() {
        let (drawn, colors) = draw_in_first_tile(
            (500.0, 10.0, 530.0, 40.0),
            (-100.0, 5.0),
            1.0,
            &[
                (399, 20),
                (400, 20),
                (411, 20),
                (412, 20),
                (429, 20),
                (430, 20),
                (411, 14),
            ],
        );

        let white = skia::Color::WHITE;
        assert!(drawn);
        assert_eq!(colors, [white, RED, RED, BLUE, BLUE, white, white]);
    }

    #[test]
    fn draws_one_pixel_past_the_tile_edges() {
        let (drawn, colors) = draw_in_first_tile(
            (500.0, 10.0, 530.0, 40.0),
            (0.0, 0.0),
            1.0,
            &[(511, 20), (512, 20), (513, 20)],
        );

        assert!(drawn);
        assert_eq!(colors, [RED, BLUE, skia::Color::WHITE]);
    }

    #[test]
    fn draws_nothing_when_a_tile_is_missing() {
        let (drawn, colors) =
            draw_in_first_tile((10.0, 500.0, 40.0, 530.0), (0.0, -100.0), 1.0, &[(20, 405)]);

        assert!(!drawn);
        assert_eq!(colors, [skia::Color::WHITE]);
    }

    #[test]
    fn a_missing_tile_does_not_matter_until_the_drag_shows_it() {
        let (drawn, colors) =
            draw_in_first_tile((10.0, 500.0, 40.0, 530.0), (0.0, 0.0), 1.0, &[(20, 505)]);

        assert!(drawn);
        assert_eq!(colors, [RED]);
    }

    #[test]
    fn draws_nothing_after_a_zoom() {
        let (drawn, _) = draw_in_first_tile((10.0, 10.0, 40.0, 40.0), (0.0, 0.0), 2.0, &[]);

        assert!(!drawn);
    }
}
