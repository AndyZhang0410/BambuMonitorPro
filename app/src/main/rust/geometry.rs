// Fixed-point layout shared with Extrusions.kt. Four XY corners, low/high Z, tool.
type Segment = [u16; 11];

fn fixed(v: f64) -> u16 {
    ((v + 8.0) * 200.0).round() as u16
}

fn ends(x: f64, y: f64, u: f64, v: f64) -> [u16; 4] {
    [fixed(x + u), fixed(y + v), fixed(x - u), fixed(y - v)]
}

#[derive(Default)]
struct Path {
    data: Vec<Segment>,
    layers: Vec<i32>,
    bounds: [f64; 7],
    start: usize,
    last: (f64, f64),
    first: (f64, f64),
    first_dir: (f64, f64, f64),
    prev_dir: (f64, f64, f64),
    radius: f64,
    overflow: bool,
}

impl Path {
    fn join(
        &mut self,
        i: usize,
        j: usize,
        (x, y): (f64, f64),
        (ax, ay, a): (f64, f64, f64),
        (bx, by, b): (f64, f64, f64),
    ) {
        let dot = (ax * bx + ay * by) / (a * b);
        if dot < -0.5
            || self.radius * (ax * by - ay * bx).abs() > 0.49 * a.min(b) * a * b * (1.0 + dot)
        {
            return;
        }
        let k = self.radius / (1.0 + dot);
        let end = ends(x, y, -(ay / a + by / b) * k, (ax / a + bx / b) * k);
        self.data[i][4..8].copy_from_slice(&end);
        self.data[j][..4].copy_from_slice(&end);
    }

    fn add(
        &mut self,
        (x, y): (f64, f64),
        (ex, ey): (f64, f64),
        s: &State,
        limit: usize,
    ) -> Result<(), ()> {
        let n = self.data.len();
        if n >= limit {
            // Priming moves are discarded at the first layer marker.
            self.overflow = true;
            return if s.first_layer { Err(()) } else { Ok(()) };
        }
        if n == self.data.capacity() {
            self.data
                .try_reserve_exact(n.max(2048).min(limit - n))
                .map_err(|_| ())?;
        }
        let (dx, dy) = (ex - x, ey - y);
        // Each direction is used by both adjacent joins. Compute its norm once.
        let len = dx.hypot(dy);
        let direction = (dx, dy, len);
        let (hi, lo) = (fixed(s.z), fixed(s.z - s.height));
        let r = s.width * 0.5;
        let (u, v) = (-dy * r / len, dx * r / len);
        let [a, b, c, d] = ends(x - v, y + u, u, v);
        let [e, f, g, h] = ends(ex + v, ey - u, u, v);
        self.data.push([a, b, c, d, e, f, g, h, lo, hi, s.tool]);
        if n > 0
            && self.last == (x, y)
            && self.radius == r
            && self.data[n - 1][8..] == [lo, hi, s.tool]
        {
            self.join(n - 1, n, (x, y), self.prev_dir, direction);
        } else {
            self.start = n;
            self.first = (x, y);
            self.first_dir = direction;
        }
        self.radius = r;
        self.last = (ex, ey);
        self.prev_dir = direction;
        if self.first == (ex, ey) {
            self.join(n, self.start, (ex, ey), direction, self.first_dir);
            self.last.0 = f64::NAN;
        }
        let [l, r0, f0, b0, min_z, max_z, first] = self.bounds;
        let extent = [
            x.min(ex) - r,
            x.max(ex) + r,
            y.min(ey) - r,
            y.max(ey) + r,
            lo as f64,
            hi as f64,
            hi as f64,
        ];
        self.bounds = if n == 0 {
            extent
        } else {
            [
                l.min(extent[0]),
                r0.max(extent[1]),
                f0.min(extent[2]),
                b0.max(extent[3]),
                min_z.min(extent[4]),
                max_z.max(extent[5]),
                first.min(extent[6]),
            ]
        };
        Ok(())
    }
}
