use image::{imageops, RgbImage};
use rayon::prelude::*;

/// Applies sensor orientation rotation (0, 90, 180, 270) and optional front-camera horizontal mirror.
pub fn orient_image(img: RgbImage, rotation_degrees: i32, mirror_horizontal: bool) -> RgbImage {
    let normalized = ((rotation_degrees % 360) + 360) % 360;
    let rotated = match normalized {
        90 => imageops::rotate90(&img),
        180 => imageops::rotate180(&img),
        270 => imageops::rotate270(&img),
        _ => img,
    };
    if mirror_horizontal {
        imageops::flip_horizontal(&rotated)
    } else {
        rotated
    }
}

/// Applies software digital zoom beyond the Camera2 HAL zoom ceiling (e.g., 10x -> 30x).
/// Crops center by `extra_zoom`, upscales back smoothly using Catmull-Rom bicubic interpolation,
/// and applies a light unsharp mask to preserve edge micro-contrast without harsh haloing.
pub fn apply_software_zoom(img: RgbImage, extra_zoom: f32) -> RgbImage {
    if extra_zoom <= 1.02 {
        return img;
    }

    let orig_w = img.width();
    let orig_h = img.height();
    let crop_w = ((orig_w as f32) / extra_zoom).round().max(32.0) as u32;
    let crop_h = ((orig_h as f32) / extra_zoom).round().max(32.0) as u32;
    let crop_x = (orig_w.saturating_sub(crop_w)) / 2;
    let crop_y = (orig_h.saturating_sub(crop_h)) / 2;

    let cropped = imageops::crop_imm(&img, crop_x, crop_y, crop_w, crop_h).to_image();

    // Cap upscale output to 4096 on the long edge to keep 30x zoom snappy and avoid bloated files
    let long_edge = orig_w.max(orig_h).min(4096);
    let (target_w, target_h) = if orig_w >= orig_h {
        let h = ((long_edge as f64) * (orig_h as f64) / (orig_w as f64)).round() as u32;
        (long_edge, h.max(1))
    } else {
        let w = ((long_edge as f64) * (orig_w as f64) / (orig_h as f64)).round() as u32;
        (w.max(1), long_edge)
    };

    let upscaled = imageops::resize(&cropped, target_w, target_h, imageops::FilterType::CatmullRom);
    apply_fast_unsharp(&upscaled, 0.32)
}

/// Fast 3x3 cross unsharp mask in parallel to restore crispness after high digital zoom.
fn apply_fast_unsharp(src: &RgbImage, amount: f32) -> RgbImage {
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
                    let sharpened = center + (center - blur) * amount;
                    out_row[i + c] = sharpened.clamp(0.0, 255.0) as u8;
                }
            }
        });

    RgbImage::from_raw(w as u32, h as u32, dst).unwrap_or_else(|| src.clone())
}
