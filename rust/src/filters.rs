use image::RgbImage;
use rayon::prelude::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum FilterPreset {
    Original = 0,
    LeicaAuthentic = 1,
    LeicaVibrant = 2,
    TokyoAiry = 3,
}

impl FilterPreset {
    pub fn from_id(id: i32) -> Self {
        match id {
            1 => Self::LeicaAuthentic,
            2 => Self::LeicaVibrant,
            3 => Self::TokyoAiry,
            _ => Self::Original,
        }
    }

    pub fn watermark_label(self) -> &'static str {
        match self {
            Self::Original => "ORIGINAL",
            Self::LeicaAuthentic => "LEICA AUTHENTIC",
            Self::LeicaVibrant => "LEICA VIBRANT",
            Self::TokyoAiry => "TOKYO AIRY",
        }
    }
}

#[inline]
fn clamp_u8(v: f32) -> u8 {
    (v.clamp(0.0, 1.0) * 255.0 + 0.5) as u8
}

/// Applies preset color grading + optional EV offset in parallel across rows.
/// Formulas match the live OpenGL ES fragment shader so preview == final photo.
pub fn apply_filter(img: &mut RgbImage, preset: FilterPreset, ev_bias: f32) {
    if preset == FilterPreset::Original && ev_bias.abs() < 0.001 {
        return;
    }

    let width = img.width() as usize;
    let height = img.height() as usize;
    if width == 0 || height == 0 {
        return;
    }

    let ev_mul = 2.0_f32.powf(ev_bias * 0.45);
    let half_w = width as f32 * 0.5;
    let half_h = height as f32 * 0.5;
    let inv_max_dist_sq = 1.0 / (half_w * half_w + half_h * half_h).max(1.0);
    let row_stride = width * 3;

    img.as_mut()
        .par_chunks_exact_mut(row_stride)
        .enumerate()
        .for_each(|(y, row)| {
            let dy = y as f32 - half_h;
            let dy_sq = dy * dy;

            for x in 0..width {
                let idx = x * 3;
                let mut r = (row[idx] as f32 / 255.0) * ev_mul;
                let mut g = (row[idx + 1] as f32 / 255.0) * ev_mul;
                let mut b = (row[idx + 2] as f32 / 255.0) * ev_mul;

                match preset {
                    FilterPreset::Original => {}
                    FilterPreset::LeicaAuthentic => {
                        // Deep Leica M S-curve, natural muted chroma, subtle warm mids / cool shadows, optical vignette
                        r = if r < 0.5 {
                            2.0 * r * r * 0.92 + r * 0.08
                        } else {
                            1.0 - 2.0 * (1.0 - r) * (1.0 - r) * 0.92
                        };
                        g = if g < 0.5 {
                            2.0 * g * g * 0.94 + g * 0.06
                        } else {
                            1.0 - 2.0 * (1.0 - g) * (1.0 - g) * 0.94
                        };
                        b = if b < 0.5 {
                            2.0 * b * b * 0.90 + b * 0.10
                        } else {
                            1.0 - 2.0 * (1.0 - b) * (1.0 - b) * 0.96
                        };

                        let lum = 0.299 * r + 0.587 * g + 0.114 * b;
                        r = lum + (r - lum) * 0.93 + 0.012 * (1.0 - lum);
                        g = lum + (g - lum) * 0.92;
                        b = lum + (b - lum) * 0.94 - 0.010 * lum;

                        let dx = x as f32 - half_w;
                        let vig = 1.0 - 0.40 * ((dx * dx + dy_sq) * inv_max_dist_sq);
                        r *= vig;
                        g *= vig;
                        b *= vig;
                    }
                    FilterPreset::LeicaVibrant => {
                        // Clean brightness lift, punchy contrast, vivid Leica Vibrant saturation
                        r = (r - 0.5) * 1.14 + 0.52;
                        g = (g - 0.5) * 1.14 + 0.52;
                        b = (b - 0.5) * 1.14 + 0.52;

                        let lum = 0.299 * r + 0.587 * g + 0.114 * b;
                        r = lum + (r - lum) * 1.26;
                        g = lum + (g - lum) * 1.24;
                        b = lum + (b - lum) * 1.22;
                    }
                    FilterPreset::TokyoAiry => {
                        // Japanese street airy look: lifted shadows, soft highlight roll-off, cool cyan-blue tint
                        r = r * 0.88 + 0.06;
                        g = g * 0.91 + 0.075;
                        b = b * 0.94 + 0.105;

                        let lum = 0.299 * r + 0.587 * g + 0.114 * b;
                        r = lum + (r - lum) * 0.92 - 0.015;
                        g = lum + (g - lum) * 0.96 + 0.010;
                        b = lum + (b - lum) * 1.06 + 0.035;
                    }
                }

                row[idx] = clamp_u8(r);
                row[idx + 1] = clamp_u8(g);
                row[idx + 2] = clamp_u8(b);
            }
        });
}
