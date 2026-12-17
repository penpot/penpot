use crate::math::{Matrix, Point, Rect, Size};
use std::ops::Mul;

#[derive(Debug, Copy, Clone)]
pub(crate) struct Viewbox {
    pub pan: Point,
    pub size: Size,
    pub zoom: f32,
    pub dpr: f32,
    pub area: Rect,
}

impl Default for Viewbox {
    fn default() -> Self {
        Self {
            pan: Point::new(0.0, 0.0),
            size: Size::new(0.0, 0.0),
            zoom: 1.0,
            dpr: 1.0,
            area: Rect::new_empty(),
        }
    }
}

#[allow(dead_code)]
impl Viewbox {
    pub fn new(width: f32, height: f32) -> Self {
        let size = Size::new(width, height);
        let area = Rect::from_size(size);
        Self {
            size,
            area,
            ..Self::default()
        }
    }

    pub fn dpr_width(&self) -> f32 {
        self.size.width * self.dpr
    }

    pub fn dpr_height(&self) -> f32 {
        self.size.height * self.dpr
    }

    pub fn width(&self) -> f32 {
        self.size.width
    }

    pub fn height(&self) -> f32 {
        self.size.height
    }

    pub fn set_all(&mut self, zoom: f32, pan_x: f32, pan_y: f32) {
        self.zoom = zoom;
        self.set_pan(pan_x, pan_y);
    }

    /// Sets pan, snapped so the device-space offset (`-pan × zoom × dpr`)
    /// lands on whole device pixels. A fractional offset puts every edge on
    /// fractional device pixels, which paints an antialiased fringe that
    /// wanders while the user pans (#7751). The snap moves pan by at most
    /// half a device pixel, invisible in document space.
    pub fn set_pan(&mut self, pan_x: f32, pan_y: f32) {
        let scale = self.zoom * self.dpr;
        if scale.is_finite() && scale > 0.0 {
            self.pan.set(
                (pan_x * scale).round() / scale,
                (pan_y * scale).round() / scale,
            );
        } else {
            self.pan.set(pan_x, pan_y);
        }
        self.area.set_xywh(
            -self.pan.x,
            -self.pan.y,
            self.size.width / self.zoom,
            self.size.height / self.zoom,
        );
    }

    pub fn set_wh(&mut self, width: f32, height: f32) {
        self.size.set(width, height);
        self.area
            .set_wh(self.size.width / self.zoom, self.size.height / self.zoom);
    }

    pub fn set_dpr(&mut self, dpr: f32) {
        self.dpr = dpr;
        // The device-pixel grid changed: re-snap pan onto it.
        let (pan_x, pan_y) = (self.pan.x, self.pan.y);
        self.set_pan(pan_x, pan_y);
    }

    pub fn get_scale(&self) -> f32 {
        self.zoom * self.dpr
    }

    pub fn get_offset(&self) -> Point {
        self.area.tl().mul(self.get_scale())
    }

    pub fn pan(&self) -> Point {
        self.pan
    }

    pub fn zoom(&self) -> f32 {
        self.zoom
    }

    pub fn get_matrix(&self) -> Matrix {
        let mut matrix = Matrix::new_identity();
        matrix.post_translate(self.pan());
        matrix.post_scale((self.zoom, self.zoom), None);
        matrix
    }
}

/// Scale `dpr` down so `floor(css * dpr)` fits in `max_dim` on both axes.
/// Used when a large viewport combined with a high DPR would exceed the GPU
/// (or our surface cap) on either axis.
pub fn clamp_dpr_for_surface(css_w: f32, css_h: f32, dpr: f32, max_dim: i32) -> f32 {
    let css_w = css_w.max(1.0);
    let css_h = css_h.max(1.0);
    let dpr = dpr.max(0.0);
    let max_dim = max_dim.max(1) as f32;
    let raw_w = (css_w * dpr).floor().max(1.0);
    let raw_h = (css_h * dpr).floor().max(1.0);
    let scale = (max_dim / raw_w).min(max_dim / raw_h).min(1.0);
    dpr * scale
}

#[cfg(test)]
mod tests {
    use super::{clamp_dpr_for_surface, Viewbox};

    #[test]
    fn set_all_snaps_pan_to_whole_device_pixels() {
        // The reported #7751 case: fractional pan (0.25 doc units) at dpr 2
        // lands the device offset on a half pixel (worst case for AA).
        let mut view = Viewbox::new(1256.0, 1289.0);
        view.set_dpr(2.0);
        view.set_all(1.0, -2979.25, -1103.25);

        let offset = view.get_offset();
        // f32 division in the snap leaves sub-milli-pixel error; anything
        // below 0.5 would mean the half-pixel case is not actually fixed.
        assert!((offset.x - offset.x.round()).abs() < 1e-2);
        assert!((offset.y - offset.y.round()).abs() < 1e-2);

        // The snap moves pan by at most half a device pixel.
        assert!((view.pan.x + 2979.25).abs() * 2.0 <= 0.5 + 1e-4);
        assert!((view.pan.y + 1103.25).abs() * 2.0 <= 0.5 + 1e-4);
    }

    #[test]
    fn set_all_keeps_pan_on_grid_for_fractional_dpr() {
        let mut view = Viewbox::new(1256.0, 1289.0);
        view.set_dpr(4.0 / 3.0);
        view.set_all(1.0, -100.7, 50.3);

        let offset = view.get_offset();
        assert!((offset.x - offset.x.round()).abs() < 1e-2);
        assert!((offset.y - offset.y.round()).abs() < 1e-2);
    }

    #[test]
    fn set_dpr_resnaps_pan_onto_the_new_grid() {
        let mut view = Viewbox::new(1256.0, 1289.0);
        view.set_dpr(2.0);
        view.set_all(1.0, -100.25, 0.0);
        assert!((view.get_offset().x - 201.0).abs() < 1e-2);

        // The same pan is now a half-pixel offset at dpr 1; set_dpr must
        // re-snap it onto the new grid instead of leaving 100.5.
        view.set_dpr(1.0);
        let offset = view.get_offset();
        assert!((offset.x - offset.x.round()).abs() < 1e-2);
        assert!((offset.y - offset.y.round()).abs() < 1e-2);
    }

    #[test]
    fn set_pan_without_scale_falls_back_to_raw_pan() {
        // zoom 0 (never happens in practice) must not produce NaN pan.
        let mut view = Viewbox::new(100.0, 100.0);
        view.set_all(0.0, 12.5, -7.25);
        assert_eq!(view.pan.x, 12.5);
        assert_eq!(view.pan.y, -7.25);
    }

    #[test]
    fn clamp_dpr_keeps_hidpi_viewport_under_cap() {
        let dpr = clamp_dpr_for_surface(2560.0, 1440.0, 2.0, 8192);
        assert!((dpr - 2.0).abs() < 1e-5);
        assert!((2560.0 * dpr).floor() <= 8192.0);
    }

    #[test]
    fn clamp_dpr_caps_very_large_viewport_at_dpr2() {
        // 10240×5760 CSS at DPR 2 → 20480 px unclamped on the long edge.
        let dpr = clamp_dpr_for_surface(10240.0, 5760.0, 2.0, 8192);
        assert!((10240.0 * dpr).floor() <= 8192.0);
        assert!((5760.0 * dpr).floor() <= 8192.0);
        assert!(dpr < 2.0);
    }

    #[test]
    fn clamp_dpr_caps_large_viewport_at_dpr2() {
        let dpr = clamp_dpr_for_surface(5120.0, 2880.0, 2.0, 8192);
        assert!((5120.0 * dpr).floor() <= 8192.0);
        assert!(dpr < 2.0);
        assert!(dpr > 1.0);
    }

    #[test]
    fn clamp_dpr_physical_size_is_floor_of_css_times_dpr() {
        let css_w = 5120.0;
        let css_h = 2880.0;
        let dpr = clamp_dpr_for_surface(css_w, css_h, 2.0, 8192);
        let phys_w = (css_w * dpr).floor();
        let phys_h = (css_h * dpr).floor();
        assert!(phys_w <= 8192.0);
        assert!(phys_h <= 8192.0);
        assert!((css_w * dpr - phys_w).abs() < 1.0);
        assert!((css_h * dpr - phys_h).abs() < 1.0);
    }
}
