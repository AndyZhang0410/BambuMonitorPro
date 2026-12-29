use super::Segment;

// Each vertex is a normalized SHORT4 position, identity tangent quaternion
// and sRGB color. Match Kotlin's Math.round (negative ties round toward +inf).
fn quantize(v: f32) -> i16 {
    let v = v.clamp(-32767.0, 32767.0);
    let base = v.floor();
    (base as i32 + i32::from(v - base >= 0.5)) as i16
}

#[repr(C)]
struct Vertex {
    position: [i16; 4],
    tangent: [u8; 4],
    color: [u8; 4],
}

// All lengths and the capacity of the direct output buffer are checked
// in bridge.c. No heap allocation or JNI callbacks while inputs are pinned.
#[no_mangle]
pub unsafe extern "C" fn pack_batch(
    data: *const Segment,
    total: usize,
    order: *const i32,
    low: *const u16,
    colors: *const i32,
    palette_size: usize,
    count: usize,
    out: *mut u8,
    cx: i32,
    cy: i32,
    cz: f32,
    scale: f32,
) -> i32 {
    let data = unsafe { std::slice::from_raw_parts(data, total) };
    let low = unsafe { std::slice::from_raw_parts(low, total) };
    let order = unsafe { std::slice::from_raw_parts(order, count) };
    let colors = unsafe { std::slice::from_raw_parts(colors, palette_size) };
    for (index, &offset) in order.iter().enumerate() {
        let i = offset as usize / 11;
        let Some(seg) = data.get(i) else {
            return 0;
        };
        let Some(&rgb) = colors.get(seg[10] as usize) else {
            return 0;
        };
        let color = [(rgb >> 16) as u8, (rgb >> 8) as u8, rgb as u8, 255];
        let z0 = quantize((low[i] as f32 - cz) * scale);
        let z1 = quantize((seg[9] as f32 - cz) * scale);
        for (corner, p) in [0, 2, 6, 4].into_iter().enumerate() {
            let x = quantize((seg[p] as i32 - cx) as f32 * scale);
            let y = quantize((seg[p + 1] as i32 - cy) as f32 * scale);
            let vertex = |z| Vertex {
                position: [x, y, z, 32767],
                tangent: [0, 0, 0, 127],
                color,
            };
            unsafe {
                let dst = out.cast::<Vertex>().add(index * 8 + corner);
                dst.write_unaligned(vertex(z0));
                dst.add(4).write_unaligned(vertex(z1));
            }
        }
    }
    1
}

// Only used while dragging. Keep the original vertex buffer and link the
// endpoints of short, nearly straight runs using a smaller index buffer.
// A batch never crosses a material, height, print boundary, or open gap.
type Prism = [Vertex; 8];

fn same(a: &Vertex, b: &Vertex) -> bool {
    a.position == b.position && a.color == b.color
}

fn welded(a: &Prism, b: &Prism) -> bool {
    same(&a[3], &b[0]) && same(&a[2], &b[1]) && same(&a[7], &b[4]) && same(&a[6], &b[5])
}

// Test both sides of the stroke, including the miter. Require forward motion
// along the chord so that folds, tiny closed loops and sharp reversals survive.
fn straight(run: &[Prism], tol: f32) -> bool {
    for (from, to) in [(0, 3), (1, 2)] {
        let a = run[0][from].position;
        let b = run[run.len() - 1][to].position;
        let dx = b[0] as f32 - a[0] as f32;
        let dy = b[1] as f32 - a[1] as f32;
        let length2 = dx * dx + dy * dy;
        if length2 < 1.0 {
            return false;
        }
        let mut prev = 0.0;
        for p in &run[1..] {
            let x = p[from].position[0] as f32 - a[0] as f32;
            let y = p[from].position[1] as f32 - a[1] as f32;
            let s = x * dx + y * dy;
            let offset = x * dy - y * dx;
            if s < prev || s > length2 || offset * offset > tol * tol * length2 {
                return false;
            }
            prev = s;
        }
    }
    true
}

fn connect(input: &[Prism], offset: usize, out: &mut [u16], used: &mut usize, tolerance: f32) {
    let mut i = 0;
    while i < input.len() {
        let mut j = i + 1;
        while j < input.len()
            && j - i < 16
            && welded(&input[j - 1], &input[j])
            && straight(&input[i..=j], tolerance)
        {
            j += 1;
        }
        let a = ((i + offset) * 8) as u16;
        let b = ((j - 1 + offset) * 8) as u16;
        let mut push = |face: [u16; 6]| {
            out[*used..*used + 6].copy_from_slice(&face);
            *used += 6;
        };
        push([a, b + 2, a + 1, a, b + 3, b + 2]);
        push([a + 4, a + 5, b + 6, a + 4, b + 6, b + 7]);
        if i == 0 || !welded(&input[i - 1], &input[i]) {
            push([a, a + 1, a + 5, a, a + 5, a + 4]);
        }
        push([a + 1, b + 2, b + 6, a + 1, b + 6, a + 5]);
        if j == input.len() || !welded(&input[j - 1], &input[j]) {
            push([b + 2, b + 3, b + 7, b + 2, b + 7, b + 6]);
        }
        push([b + 3, a, a + 4, b + 3, a + 4, b + 7]);
        i = j;
    }
}

#[no_mangle]
pub unsafe extern "C" fn motion_indices(
    vertices: *const u8,
    out: *mut u16,
    n: usize,
    split: usize,
    tolerance: f32,
) -> i64 {
    if n > 8192 || split > n || (vertices as usize | out as usize) & 1 != 0 {
        return 0;
    }
    let prisms = unsafe { std::slice::from_raw_parts(vertices.cast::<Prism>(), n) };
    let result = unsafe { std::slice::from_raw_parts_mut(out, n * 36) };
    let mut len = 0;
    connect(&prisms[..split], 0, result, &mut len, tolerance);
    let boundary = len;
    connect(&prisms[split..], split, result, &mut len, tolerance);
    ((boundary as i64) << 32) | len as i64
}
