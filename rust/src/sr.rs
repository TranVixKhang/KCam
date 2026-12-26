use image::{imageops, RgbImage};
use rayon::prelude::*;

/// Aligns and fuses a burst of frames into a cleaner, sharper image,
/// and optionally performs a 2x Super-Resolution upscale (~12.5MP -> ~50MP).
pub fn fuse_burst_and_sr(mut frames: Vec<RgbImage>, upscale_2x: bool) -> Result<RgbImage, String> {
    if frames.is_empty() {
        return Err("No frames provided for burst fusion".to_string());
    }
    if frames.len() == 1 {
        let base = frames.remove(0);
        return Ok(if upscale_2x {
            let up = upscale_image(&base, 2.0);
            sharpen_unsharp(&up, 0.34)
        } else {
            base
        });
    }

    let ref_img = frames.remove(0);
    let w = ref_img.width();
    let h = ref_img.height();

    // Estimate integer pixel shift (dx, dy) for each secondary frame relative to ref_img.
    // Frames with matching dimensions and modest hand-shake (<= 28px) are fused.
    let aligned_shifts: Vec<(RgbImage, i32, i32, f32)> = frames
        .into_par_iter()
        .filter(|f| f.width() == w && f.height() == h)
        .map(|f| {
            let (dx, dy, sad) = estimate_shift(&ref_img, &f, 24);
            (f, dx, dy, sad)
        })
        .collect();

    let ref_raw = ref_img.as_raw();
    let stride = (w as usize) * 3;
    let mut fused_raw = vec![0u8; ref_raw.len()];

    // Parallel row-wise robust temporal fusion (reduces noise & rejects ghosting/motion).
    let max_sad_threshold = 38.0_f32;
    let valid_secondaries: Vec<(&[u8], i32, i32)> = aligned_shifts
        .iter()
        .filter(|(_, _, _, sad)| *sad < max_sad_threshold)
        .map(|(img, dx, dy, _)| (img.as_raw().as_slice(), *dx, *dy))
        .collect();

    if valid_secondaries.is_empty() {
        let base = ref_img;
        return Ok(if upscale_2x {
            let up = upscale_image(&base, 2.0);
            sharpen_unsharp(&up, 0.34)
        } else {
            base
        });
    }

    let wi = w as i32;
    let hi = h as i32;

    fused_raw
        .par_chunks_exact_mut(stride)
        .enumerate()
        .for_each(|(y, out_row)| {
            let yi = y as i32;
            let ref_row = &ref_raw[y * stride..(y + 1) * stride];

            for x in 0..(w as usize) {
                let xi = x as i32;
                let base_i = x * 3;
                let r0 = ref_row[base_i] as f32;
                let g0 = ref_row[base_i + 1] as f32;
                let b0 = ref_row[base_i + 2] as f32;

                // Anchor weight favors reference frame to keep edges sharp
                let mut sum_w = 1.35_f32;
                let mut sum_r = r0 * sum_w;
                let mut sum_g = g0 * sum_w;
                let mut sum_b = b0 * sum_w;

                for (sec_raw, dx, dy) in &valid_secondaries {
                    let sx = xi + *dx;
                    let sy = yi + *dy;
                    if sx < 0 || sy < 0 || sx >= wi || sy >= hi {
                        continue;
                    }
                    let si = (sy as usize) * stride + (sx as usize) * 3;
                    let rs = sec_raw[si] as f32;
                    let gs = sec_raw[si + 1] as f32;
                    let bs = sec_raw[si + 2] as f32;

                    // Ghost rejection weight: if a pixel moved strongly between frames, downweight it
                    let diff = ((r0 - rs).abs() + (g0 - gs).abs() + (b0 - bs).abs()) * 0.3333;
                    let w_px = (1.0 - (diff / 34.0)).clamp(0.0, 1.0);
                    if w_px > 0.05 {
                        sum_r += rs * w_px;
                        sum_g += gs * w_px;
                        sum_b += bs * w_px;
                        sum_w += w_px;
                    }
                }

                out_row[base_i] = (sum_r / sum_w).clamp(0.0, 255.0) as u8;
                out_row[base_i + 1] = (sum_g / sum_w).clamp(0.0, 255.0) as u8;
                out_row[base_i + 2] = (sum_b / sum_w).clamp(0.0, 255.0) as u8;
            }
        });

    let fused = RgbImage::from_raw(w, h, fused_raw).unwrap_or(ref_img);
    if upscale_2x {
        let up = upscale_image(&fused, 2.0);
        Ok(sharpen_unsharp(&up, 0.38))
    } else {
        Ok(sharpen_unsharp(&fused, 0.22))
    }
}

/// Coarse-to-fine block matching on a central luminance patch.
/// Returns (dx, dy, mean_abs_diff) such that sec(x + dx, y + dy) best matches ref(x, y).
fn estimate_shift(ref_img: &RgbImage, sec_img: &RgbImage, max_shift: i32) -> (i32, i32, f32) {
    let w = ref_img.width() as i32;
    let h = ref_img.height() as i32;
    let patch_half = (w.min(h) / 6).clamp(24, 160);
    let cx = w / 2;
    let cy = h / 2;

    let ref_raw = ref_img.as_raw();
    let sec_raw = sec_img.as_raw();
    let stride = (w as usize) * 3;

    let mut best_dx = 0;
    let mut best_dy = 0;
    let mut best_sad = f32::MAX;

    let eval_sad = |dx: i32, dy: i32, step: i32| -> f32 {
        let mut total = 0.0_f32;
        let mut count = 0u32;
        let mut py = -patch_half;
        while py <= patch_half {
            let ry = cy + py;
            let sy = ry + dy;
            if ry >= 0 && ry < h && sy >= 0 && sy < h {
                let mut px = -patch_half;
                while px <= patch_half {
                    let rx = cx + px;
                    let sx = rx + dx;
                    if rx >= 0 && rx < w && sx >= 0 && sx < w {
                        let ri = (ry as usize) * stride + (rx as usize) * 3;
                        let si = (sy as usize) * stride + (sx as usize) * 3;
                        let rl = 0.299 * ref_raw[ri] as f32
                            + 0.587 * ref_raw[ri + 1] as f32
                            + 0.114 * ref_raw[ri + 2] as f32;
                        let sl = 0.299 * sec_raw[si] as f32
                            + 0.587 * sec_raw[si + 1] as f32
                            + 0.114 * sec_raw[si + 2] as f32;
                        total += (rl - sl).abs();
                        count += 1;
                    }
                    px += step;
                }
            }
            py += step;
        }
        if count == 0 { f32::MAX } else { total / count as f32 }
    };

    // Coarse search (step 4)
    let mut dy = -max_shift;
    while dy <= max_shift {
        let mut dx = -max_shift;
        while dx <= max_shift {
            let sad = eval_sad(dx, dy, 10);
            if sad < best_sad {
                best_sad = sad;
                best_dx = dx;
                best_dy = dy;
            }
            dx += 4;
        }
        dy += 4;
    }

    // Fine search around coarse optimum (step 1)
    let (cdx, cdy) = (best_dx, best_dy);
    for dy in (cdy - 3)..=(cdy + 3) {
        for dx in (cdx - 3)..=(cdx + 3) {
            let sad = eval_sad(dx, dy, 6);
            if sad < best_sad {
                best_sad = sad;
                best_dx = dx;
                best_dy = dy;
            }
        }
    }

    (best_dx, best_dy, best_sad)
}

fn upscale_image(src: &RgbImage, factor: f32) -> RgbImage {
    // Cap long edge at 8160 (~50MP for 4:3) to keep memory safe & save snappy on 8GB/12GB phones
    let mut tw = ((src.width() as f32) * factor).round() as u32;
    let mut th = ((src.height() as f32) * factor).round() as u32;
    let max_edge = tw.max(th);
    if max_edge > 8160 {
        let scale = 8160.0 / (max_edge as f32);
        tw = ((tw as f32) * scale).round().max(1.0) as u32;
        th = ((th as f32) * scale).round().max(1.0) as u32;
    }
    imageops::resize(src, tw, th, imageops::FilterType::CatmullRom)
}

fn sharpen_unsharp(src: &RgbImage, amount: f32) -> RgbImage {
    let w = src.width() as usize;
    let h = src.height() as usize;
    if w < 3 || h < 3 {
        return src.clone();
    }

    let src_buf = src.as_raw();
    let mut dst = vec![0u8; src_buf.len()];
    let stride = w * 3;

    dst.par_chunks_exact_mut(stride)
        .enumerate()
        .for_each(|(y, out_row)| {
            if y == 0 || y + 1 == h {
                out_row.copy_from_slice(&src_buf[y * stride..(y + 1) * stride]);
                return;
            }
            let prev_row = &src_buf[(y - 1) * stride..y * stride];
            let curr_row = &src_buf[y * stride..(y + 1) * stride];
            let next_row = &src_buf[(y + 1) * stride..(y + 2) * stride];

            out_row[0..3].copy_from_slice(&curr_row[0..3]);
            out_row[stride - 3..stride].copy_from_slice(&curr_row[stride - 3..stride]);

            for x in 1..(w - 1) {
                let i = x * 3;
                for c in 0..3 {
                    let center = curr_row[i + c] as f32;
                    let blur = (prev_row[i + c] as f32
                        + next_row[i + c] as f32
                        + curr_row[i - 3 + c] as f32
                        + curr_row[i + 3 + c] as f32)
                        * 0.25;
                    let val = center + (center - blur) * amount;
                    out_row[i + c] = val.clamp(0.0, 255.0) as u8;
                }
            }
        });

    RgbImage::from_raw(w as u32, h as u32, dst).unwrap_or_else(|| src.clone())
}
