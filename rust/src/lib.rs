pub mod filters;
pub mod sr;
pub mod zoom;

use filters::{apply_filter, FilterPreset};
use image::codecs::jpeg::JpegEncoder;
use jni::objects::{JByteArray, JClass, JObjectArray, JString};
use jni::sys::{jboolean, jfloat, jint};
use jni::JNIEnv;
use rayon::prelude::*;
use sr::fuse_burst_and_sr;
use zoom::{apply_software_zoom, orient_image};

pub struct ProcessParams {
    pub preset: FilterPreset,
    pub ev_bias: f32,
    pub extra_zoom: f32,
    pub rotation_degrees: i32,
    pub mirror_horizontal: bool,
    pub upscale_2x: bool,
    pub jpeg_quality: u8,
}

/// Core pure-Rust single-frame image pipeline:
/// JPEG decode -> orient/mirror -> software zoom (up to 30x) -> Leica/Tokyo color grade -> JPEG encode.
pub fn process_jpeg_bytes(input_jpeg: &[u8], params: &ProcessParams) -> Result<Vec<u8>, String> {
    process_burst_jpeg_bytes(&[input_jpeg], params)
}

/// Multi-frame burst Super-Resolution pipeline:
/// Parallel JPEG decode -> align & fuse frames -> orient/mirror -> software zoom or 2x SR upscale -> color grade -> JPEG encode.
pub fn process_burst_jpeg_bytes(
    input_frames: &[&[u8]],
    params: &ProcessParams,
) -> Result<Vec<u8>, String> {
    if input_frames.is_empty() {
        return Err("No input frames provided".to_string());
    }

    let decoded_frames: Vec<_> = input_frames
        .par_iter()
        .filter_map(|bytes| image::load_from_memory(bytes).ok().map(|img| img.to_rgb8()))
        .collect();

    if decoded_frames.is_empty() {
        return Err("Failed to decode any JPEG frame".to_string());
    }

    let want_sr_upscale = params.upscale_2x && params.extra_zoom <= 1.02;
    let fused = if decoded_frames.len() > 1 || want_sr_upscale {
        fuse_burst_and_sr(decoded_frames, want_sr_upscale)?
    } else {
        decoded_frames.into_iter().next().unwrap()
    };

    let oriented = orient_image(fused, params.rotation_degrees, params.mirror_horizontal);
    let mut graded = apply_software_zoom(oriented, params.extra_zoom);
    apply_filter(&mut graded, params.preset, params.ev_bias);

    let mut out = Vec::with_capacity(input_frames[0].len().max(128 * 1024));
    let mut encoder = JpegEncoder::new_with_quality(&mut out, params.jpeg_quality.clamp(70, 98));
    encoder
        .encode_image(&graded)
        .map_err(|e| format!("JPEG encode failed: {e}"))?;

    Ok(out)
}

#[no_mangle]
pub extern "system" fn Java_com_kcam_app_NativeProcessor_processPhoto<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    input_bytes: JByteArray<'local>,
    filter_id: jint,
    ev_bias: jfloat,
    extra_zoom: jfloat,
    rotation_degrees: jint,
    mirror_horizontal: jboolean,
) -> JByteArray<'local> {
    let raw = match env.convert_byte_array(&input_bytes) {
        Ok(b) => b,
        Err(_) => return input_bytes,
    };

    let params = ProcessParams {
        preset: FilterPreset::from_id(filter_id),
        ev_bias,
        extra_zoom,
        rotation_degrees,
        mirror_horizontal: mirror_horizontal != 0,
        upscale_2x: false,
        jpeg_quality: 94,
    };

    match process_jpeg_bytes(&raw, &params) {
        Ok(encoded) => env.byte_array_from_slice(&encoded).unwrap_or(input_bytes),
        Err(_) => input_bytes,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kcam_app_NativeProcessor_processBurstPhoto<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    frames_array: JObjectArray<'local>,
    filter_id: jint,
    ev_bias: jfloat,
    extra_zoom: jfloat,
    rotation_degrees: jint,
    mirror_horizontal: jboolean,
    upscale_2x: jboolean,
) -> JByteArray<'local> {
    let count = env.get_array_length(&frames_array).unwrap_or(0);
    let mut owned_frames: Vec<Vec<u8>> = Vec::with_capacity(count as usize);

    for i in 0..count {
        if let Ok(obj) = env.get_object_array_element(&frames_array, i) {
            let jbytes: JByteArray<'_> = obj.into();
            if let Ok(vec) = env.convert_byte_array(&jbytes) {
                if !vec.is_empty() {
                    owned_frames.push(vec);
                }
            }
        }
    }

    if owned_frames.is_empty() {
        return env.byte_array_from_slice(&[]).expect("alloc empty");
    }

    let params = ProcessParams {
        preset: FilterPreset::from_id(filter_id),
        ev_bias,
        extra_zoom,
        rotation_degrees,
        mirror_horizontal: mirror_horizontal != 0,
        upscale_2x: upscale_2x != 0,
        jpeg_quality: 94,
    };

    let slices: Vec<&[u8]> = owned_frames.iter().map(|v| v.as_slice()).collect();
    match process_burst_jpeg_bytes(&slices, &params) {
        Ok(encoded) => env.byte_array_from_slice(&encoded).unwrap_or_else(|_| {
            env.byte_array_from_slice(&owned_frames[0]).expect("fallback frame")
        }),
        Err(_) => env
            .byte_array_from_slice(&owned_frames[0])
            .expect("fallback frame"),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kcam_app_NativeProcessor_engineVersion<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    env.new_string("KCam Rust Core 0.3.0 (rayon + SR)")
        .expect("Failed to allocate JNI version string")
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{Rgb, RgbImage};

    fn make_test_jpeg(w: u32, h: u32) -> Vec<u8> {
        let mut img = RgbImage::new(w, h);
        for y in 0..h {
            for x in 0..w {
                img.put_pixel(
                    x,
                    y,
                    Rgb([
                        ((x * 255) / w.max(1)) as u8,
                        ((y * 255) / h.max(1)) as u8,
                        140,
                    ]),
                );
            }
        }
        let mut buf = Vec::new();
        JpegEncoder::new_with_quality(&mut buf, 95)
            .encode_image(&img)
            .unwrap();
        buf
    }

    fn make_noisy_frame(w: u32, h: u32, seed: u32) -> Vec<u8> {
        let mut img = RgbImage::new(w, h);
        for y in 0..h {
            for x in 0..w {
                let hash = (x.wrapping_mul(374761393))
                    .wrapping_add(y.wrapping_mul(668265263))
                    .wrapping_add(seed.wrapping_mul(1442695041));
                let noise = ((hash % 31) as i32) - 15;
                let base = if (x / 16 + y / 16) % 2 == 0 { 110 } else { 150 };
                let v = (base + noise).clamp(0, 255) as u8;
                img.put_pixel(x, y, Rgb([v, v, v]));
            }
        }
        let mut buf = Vec::new();
        JpegEncoder::new_with_quality(&mut buf, 98)
            .encode_image(&img)
            .unwrap();
        buf
    }

    #[test]
    fn test_leica_authentic_preserves_dimensions_without_watermark() {
        let src = make_test_jpeg(600, 800);
        let out = process_jpeg_bytes(
            &src,
            &ProcessParams {
                preset: FilterPreset::LeicaAuthentic,
                ev_bias: 0.0,
                extra_zoom: 1.0,
                rotation_degrees: 0,
                mirror_horizontal: false,
                upscale_2x: false,
                jpeg_quality: 94,
            },
        )
        .unwrap();

        let decoded = image::load_from_memory(&out).unwrap().to_rgb8();
        assert_eq!(decoded.width(), 600);
        assert_eq!(decoded.height(), 800);
    }

    #[test]
    fn test_tokyo_airy_lifts_shadows_and_shifts_cool() {
        let mut img = RgbImage::from_pixel(64, 64, Rgb([40, 40, 40]));
        apply_filter(&mut img, FilterPreset::TokyoAiry, 0.0);
        let p = img.get_pixel(32, 32);
        assert!(p.0[2] > p.0[0], "Tokyo Airy should have cooler blue channel than red");
        assert!(p.0[0] > 40, "Tokyo Airy should lift deep shadows");
    }

    #[test]
    fn test_software_zoom_3x_and_front_mirror() {
        let src = make_test_jpeg(800, 600);
        let out = process_jpeg_bytes(
            &src,
            &ProcessParams {
                preset: FilterPreset::LeicaVibrant,
                ev_bias: 0.5,
                extra_zoom: 3.0,
                rotation_degrees: 90,
                mirror_horizontal: true,
                upscale_2x: false,
                jpeg_quality: 92,
            },
        )
        .unwrap();

        let decoded = image::load_from_memory(&out).unwrap().to_rgb8();
        assert_eq!(decoded.width(), 600);
        assert_eq!(decoded.height(), 800);
    }

    #[test]
    fn test_burst_sr_doubles_resolution_and_reduces_noise() {
        let f1 = make_noisy_frame(160, 120, 1);
        let f2 = make_noisy_frame(160, 120, 2);
        let f3 = make_noisy_frame(160, 120, 3);
        let f4 = make_noisy_frame(160, 120, 4);

        let fused_out = process_burst_jpeg_bytes(
            &[&f1, &f2, &f3, &f4],
            &ProcessParams {
                preset: FilterPreset::Original,
                ev_bias: 0.0,
                extra_zoom: 1.0,
                rotation_degrees: 0,
                mirror_horizontal: false,
                upscale_2x: true,
                jpeg_quality: 95,
            },
        )
        .unwrap();

        let decoded = image::load_from_memory(&fused_out).unwrap().to_rgb8();
        assert_eq!(decoded.width(), 320);
        assert_eq!(decoded.height(), 240);

        let single = image::load_from_memory(&f1).unwrap().to_rgb8();
        let single_err: f32 = (4..12)
            .flat_map(|y| (4..12).map(move |x| (x, y)))
            .map(|(x, y)| (single.get_pixel(x, y).0[0] as f32 - 110.0).abs())
            .sum::<f32>()
            / 64.0;
        let fused_err: f32 = (8..24)
            .flat_map(|y| (8..24).map(move |x| (x, y)))
            .map(|(x, y)| (decoded.get_pixel(x, y).0[0] as f32 - 110.0).abs())
            .sum::<f32>()
            / 256.0;

        assert!(
            fused_err < single_err,
            "Burst fusion should reduce noise (fused_err={fused_err:.2} vs single_err={single_err:.2})"
        );
    }
}
