// G-code preview only. No commands are executed. Rust consumes a bounded stream
// and returns the packed cross sections used by the existing Filament renderer.
use std::f64::consts::TAU;
use std::ffi::c_void;
include!("geometry.rs");
mod mesh;

const BLOCK: usize = 65536;
const LINE: usize = 2048;
const LAYERS: usize = 10000;

struct State {
    x: f64,
    y: f64,
    z: f64,
    e: f64,
    tool: u16,
    width: f64,
    height: f64,
    relative: bool,
    relative_e: bool,
    skip: bool,
    flush: bool,
    first_layer: bool,
    next_layer: bool,
}
impl Default for State {
    fn default() -> Self {
        Self {
            x: f64::NAN,
            y: f64::NAN,
            z: 0.,
            e: 0.,
            tool: 0,
            width: 0.42,
            height: 0.2,
            relative: false,
            relative_e: false,
            skip: false,
            flush: false,
            first_layer: false,
            next_layer: false,
        }
    }
}

fn number(line: &[u8], p: &mut usize) -> f64 {
    while line.get(*p) == Some(&b' ') {
        *p += 1;
    }
    let neg = line.get(*p) == Some(&b'-');
    if neg || line.get(*p) == Some(&b'+') {
        *p += 1;
    }
    let start = *p;
    let (mut n, mut divisor, mut dot) = (0.0, 1.0, false);
    while let Some(&ch) = line.get(*p) {
        match ch {
            b'.' if !dot => dot = true,
            b'0'..=b'9' => {
                n = n * 10. + (ch - b'0') as f64;
                if dot {
                    divisor *= 10.;
                }
            }
            _ => break,
        }
        *p += 1;
    }
    if *p == start || n > 1e18 {
        f64::NAN
    } else {
        (if neg { -n } else { n }) / divisor
    }
}

struct Parser {
    s: State,
    path: Path,
    limit: usize,
}
impl Parser {
    fn comment(&mut self, line: &mut [u8]) {
        line.make_ascii_lowercase();
        let Ok(comment) = std::str::from_utf8(line) else {
            return;
        };
        let t = comment.trim();
        let s = &mut self.s;
        match t {
            "flush_start" | "wipe_start" => s.flush = true,
            "flush_end" | "wipe_end" => s.flush = false,
            "change_layer" | "layer_change" => self.layer(),
            _ => {
                if let Some((key, value)) = t.split_once(':') {
                    match key {
                        "layer" | "layer num/total_layer_count" => self.layer(),
                        "feature" | "type" => {
                            s.skip = [
                                "skirt",
                                "brim",
                                "prime tower",
                                "wipe tower",
                                "custom",
                                "purge",
                            ]
                            .iter()
                            .any(|k| value.contains(k))
                        }
                        "width" | "line_width" => {
                            if let Ok(v) = value.trim().parse::<f64>() {
                                if (0.1..=1.5).contains(&v) {
                                    s.width = v;
                                }
                            }
                        }
                        "height" | "layer_height" => {
                            if let Ok(v) = value.trim().parse::<f64>() {
                                if (0.03..=0.8).contains(&v) {
                                    s.height = v;
                                }
                            }
                        }
                        _ => (),
                    }
                }
            }
        }
    }

    fn layer(&mut self) {
        if !self.s.first_layer {
            self.path.data.clear();
            self.path.overflow = false;
            self.s.first_layer = true;
        }
        self.s.skip = false;
        self.s.next_layer = true;
    }

    fn segment(&mut self, a: (f64, f64), b: (f64, f64)) -> Result<(), ()> {
        let s = &mut self.s;
        if s.skip
            || s.flush
            || (a.0 - b.0).abs() + (a.1 - b.1).abs() < 0.0001
            || ![a.0, a.1, b.0, b.1]
                .iter()
                .all(|v| (-2.0..=258.0).contains(v))
            || !(0.0..=260.0).contains(&s.z)
        {
            return Ok(());
        }
        self.path.add(a, b, s, self.limit)?;
        if s.next_layer && self.path.layers.len() < LAYERS {
            self.path.layers.try_reserve(1).map_err(|_| ())?;
            self.path.layers.push(fixed(s.z) as i32);
            s.next_layer = false;
        }
        Ok(())
    }

    fn parse(&mut self, line: &mut [u8]) -> Result<(), ()> {
        let mut p = 0;
        while p < line.len() && line[p] <= b' ' {
            p += 1;
        }
        if p == line.len() {
            return Ok(());
        }
        let op = line[p].to_ascii_uppercase();
        p += 1;
        if op == b';' {
            self.comment(&mut line[p..]);
            return Ok(());
        }
        if !matches!(op, b'G' | b'M' | b'T') {
            return Ok(());
        }
        let cmd = number(line, &mut p);
        let s = &mut self.s;
        match op {
            b'T' => {
                if (0.0..=63.0).contains(&cmd) {
                    s.tool = cmd as u16;
                }
                return Ok(());
            }
            b'M' => {
                if cmd == 82. || cmd == 83. {
                    s.relative_e = cmd == 83.;
                }
                return Ok(());
            }
            _ => (),
        }
        if cmd == 90. || cmd == 91. {
            s.relative = cmd == 91.;
            return Ok(());
        }
        if !matches!(cmd, 0.0 | 1.0 | 2.0 | 3.0 | 92.0) {
            return Ok(());
        }
        let (x, y) = (s.x, s.y);
        let (mut a, mut b, mut z) = (x, y, s.z);
        let (mut extrusion, mut i, mut j) = (0.0, 0.0, 0.0);
        let add = s.relative && cmd != 92.;
        while p < line.len() {
            let tag = line[p].to_ascii_uppercase();
            p += 1;
            if tag == b';' || tag == b'*' {
                break;
            }
            if tag <= b' ' {
                continue;
            }
            let v = number(line, &mut p);
            if !v.is_finite() {
                continue;
            }
            match tag {
                b'X' => a = if add { x + v } else { v },
                b'Y' => b = if add { y + v } else { v },
                b'Z' => z = if add { s.z + v } else { v },
                b'I' => i = v,
                b'J' => j = v,
                b'E' => {
                    extrusion = if s.relative_e { v } else { v - s.e };
                    s.e = if s.relative_e && cmd != 92. {
                        s.e + v
                    } else {
                        v
                    };
                }
                _ => (),
            }
        }
        s.x = a;
        s.y = b;
        s.z = z;
        if cmd == 92. || extrusion <= 0. || !x.is_finite() || !y.is_finite() || s.skip || s.flush {
            return Ok(());
        }
        if cmd == 2. || cmd == 3. {
            let radius = i.hypot(j);
            if (0.001..=1000.0).contains(&radius) {
                let (cx, cy) = (x + i, y + j);
                let start = (-j).atan2(-i);
                let mut angle = (b - cy).atan2(a - cx) - start;
                if cmd == 2. && angle >= 0. {
                    angle -= TAU;
                }
                if cmd == 3. && angle <= 0. {
                    angle += TAU;
                }
                let per_turn = (TAU * (radius / 0.10).sqrt()).max(96.);
                let count = ((angle.abs() / TAU * per_turn).ceil() as usize).clamp(2, 384);
                let mut prev = (x, y);
                for k in 1..=count {
                    let theta = start + angle * k as f64 / count as f64;
                    let next = if k == count {
                        (a, b)
                    } else {
                        let (sin, cos) = theta.sin_cos();
                        (cx + cos * radius, cy + sin * radius)
                    };
                    self.segment(prev, next)?;
                    prev = next;
                }
                return Ok(());
            }
        }
        self.segment((x, y), (a, b))
    }

    fn scan(&mut self, mut read: impl FnMut(&mut [u8]) -> Result<usize, ()>) -> Result<(), ()> {
        let mut block = [0u8; BLOCK];
        let mut line = [0u8; LINE];
        let mut bytes = 0;
        let mut used = 0;
        loop {
            let n = read(&mut block)?;
            if n == 0 {
                break;
            }
            bytes += n;
            if n > BLOCK || bytes > 128 * 1024 * 1024 {
                return Err(());
            }
            for &c in &block[..n] {
                if c == b'\n' {
                    if used < LINE {
                        self.parse(&mut line[..used])?;
                    }
                    used = 0;
                } else if used < LINE {
                    line[used] = c;
                    used += 1;
                }
            }
        }
        if used > 0 && used < LINE {
            self.parse(&mut line[..used])?;
        }
        if self.path.overflow || self.path.data.is_empty() {
            Err(())
        } else {
            Ok(())
        }
    }
}

// The JNI bridge owns ctx and its references for this synchronous call only.
extern "C" {
    fn read_block(ctx: *mut c_void, dst: *mut u8) -> i32;
    fn emit(
        ctx: *mut c_void,
        segments: *const Segment,
        n: i32,
        bounds: *const f64,
        layers: *const i32,
        count: i32,
    ) -> i32;
}
#[no_mangle]
pub unsafe extern "C" fn parse_path(ctx: *mut c_void, limit: i32) -> i32 {
    if !(1..=1_500_000).contains(&limit) {
        return -1;
    }
    let mut parser = Parser {
        s: State::default(),
        path: Path::default(),
        limit: limit as usize,
    };
    if parser
        .scan(|block| {
            let n = unsafe { read_block(ctx, block.as_mut_ptr()) };
            usize::try_from(n).map_err(|_| ())
        })
        .is_err()
    {
        return -1;
    }
    let path = parser.path;
    unsafe {
        emit(
            ctx,
            path.data.as_ptr(),
            path.data.len() as i32,
            path.bounds.as_ptr(),
            path.layers.as_ptr(),
            path.layers.len() as i32,
        )
    }
}
