//! Pure-Rust TX voice DSP for SimHub Phone's baresip `aufilt` pipeline.
//!
//! Operates directly at 48 kHz mono (matching Android AAudio + Opus with zero resampling):
//! 1. 80 Hz 2nd-order Butterworth high-pass filter (removes wind/pop/handling rumble & DC).
//! 2. Pure-Rust RNNoise neural denoiser (`nnnoiseless`, 480-sample / 10 ms frames).
//! 3. Gentle soft-knee peak limiter to prevent harsh digital clipping near the microphone.

use nnnoiseless::DenoiseState;
use std::f32::consts::{FRAC_1_SQRT_2, PI};
use std::slice;

const RNNOISE_FRAME: usize = DenoiseState::FRAME_SIZE; // 480 samples (10 ms @ 48 kHz)
const HPF_CUTOFF_HZ: f32 = 80.0;
const LIMITER_KNEE: f32 = 29_000.0;
const LIMITER_HEADROOM: f32 = 3_767.0; // 32767 - 29000

struct BiquadHpf {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    z1: f32,
    z2: f32,
}

impl BiquadHpf {
    fn new(sample_rate: u32, cutoff_hz: f32) -> Self {
        let fs = (sample_rate.max(8_000)) as f32;
        let fc = cutoff_hz.clamp(20.0, fs * 0.45);
        let w0 = 2.0 * PI * fc / fs;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let q = FRAC_1_SQRT_2; // Butterworth Q = 1 / sqrt(2)
        let alpha = sin_w0 / (2.0 * q);

        let a0 = 1.0 + alpha;
        let b0 = ((1.0 + cos_w0) * 0.5) / a0;
        let b1 = -(1.0 + cos_w0) / a0;
        let b2 = ((1.0 + cos_w0) * 0.5) / a0;
        let a1 = (-2.0 * cos_w0) / a0;
        let a2 = (1.0 - alpha) / a0;

        Self {
            b0,
            b1,
            b2,
            a1,
            a2,
            z1: 0.0,
            z2: 0.0,
        }
    }

    #[inline]
    fn process(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.z1;
        self.z1 = self.b1 * x - self.a1 * y + self.z2;
        self.z2 = self.b2 * x - self.a2 * y;
        y
    }
}

#[inline]
fn soft_limit_to_i16(x: f32) -> i16 {
    if !x.is_finite() {
        return 0;
    }
    let abs = x.abs();
    let limited = if abs <= LIMITER_KNEE {
        x
    } else {
        let excess = (abs - LIMITER_KNEE) / LIMITER_HEADROOM;
        let shaped = LIMITER_KNEE + LIMITER_HEADROOM * excess.tanh();
        shaped.copysign(x)
    };
    limited.round().clamp(i16::MIN as f32, i16::MAX as f32) as i16
}

pub struct SimhubDsp {
    sample_rate: u32,
    hpf: BiquadHpf,
    denoiser: Box<DenoiseState<'static>>,
    in_buf: [f32; RNNOISE_FRAME],
    out_buf: [f32; RNNOISE_FRAME],
}

impl SimhubDsp {
    pub fn new(sample_rate: u32) -> Self {
        Self {
            sample_rate,
            hpf: BiquadHpf::new(sample_rate, HPF_CUTOFF_HZ),
            denoiser: DenoiseState::new(),
            in_buf: [0.0; RNNOISE_FRAME],
            out_buf: [0.0; RNNOISE_FRAME],
        }
    }

    pub fn process_tx_i16(&mut self, samples: &mut [i16], enable_denoise: bool) {
        if samples.is_empty() {
            return;
        }

        if enable_denoise && self.sample_rate == 48_000 && samples.len() >= RNNOISE_FRAME {
            let full_chunks = samples.len() / RNNOISE_FRAME;
            for chunk_idx in 0..full_chunks {
                let offset = chunk_idx * RNNOISE_FRAME;
                let chunk = &mut samples[offset..offset + RNNOISE_FRAME];
                for i in 0..RNNOISE_FRAME {
                    self.in_buf[i] = self.hpf.process(chunk[i] as f32);
                }
                self.denoiser.process_frame(&mut self.out_buf, &self.in_buf);
                for i in 0..RNNOISE_FRAME {
                    chunk[i] = soft_limit_to_i16(self.out_buf[i]);
                }
            }
            let rem_start = full_chunks * RNNOISE_FRAME;
            for sample in &mut samples[rem_start..] {
                let filtered = self.hpf.process(*sample as f32);
                *sample = soft_limit_to_i16(filtered);
            }
        } else {
            for sample in samples.iter_mut() {
                let filtered = self.hpf.process(*sample as f32);
                *sample = soft_limit_to_i16(filtered);
            }
        }
    }
}

#[no_mangle]
pub extern "C" fn simhub_dsp_create(sample_rate: u32) -> *mut SimhubDsp {
    Box::into_raw(Box::new(SimhubDsp::new(sample_rate)))
}

/// # Safety
/// `ctx` must be null or a pointer returned by `simhub_dsp_create`.
/// `samples` must be valid for `len` mutable `i16` elements.
#[no_mangle]
pub unsafe extern "C" fn simhub_dsp_process_tx_i16(
    ctx: *mut SimhubDsp,
    samples: *mut i16,
    len: usize,
    enable_denoise: bool,
) {
    if ctx.is_null() || samples.is_null() || len == 0 {
        return;
    }
    let dsp = &mut *ctx;
    let buf = slice::from_raw_parts_mut(samples, len);
    dsp.process_tx_i16(buf, enable_denoise);
}

/// # Safety
/// `ctx` must be null or a pointer returned by `simhub_dsp_create` not yet destroyed.
#[no_mangle]
pub unsafe extern "C" fn simhub_dsp_destroy(ctx: *mut SimhubDsp) {
    if !ctx.is_null() {
        drop(Box::from_raw(ctx));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rms(buf: &[i16]) -> f64 {
        let sum: f64 = buf.iter().map(|&s| (s as f64) * (s as f64)).sum();
        (sum / buf.len().max(1) as f64).sqrt()
    }

    #[test]
    fn hpf_attenuates_low_frequency_rumble_and_preserves_voice_band() {
        let mut dsp_low = SimhubDsp::new(48_000);
        let mut low = vec![0i16; 4800]; // 100 ms of 20 Hz rumble
        for (i, s) in low.iter_mut().enumerate() {
            let t = i as f32 / 48_000.0;
            *s = (12_000.0 * (2.0 * PI * 20.0 * t).sin()) as i16;
        }
        let low_in = rms(&low[2400..]);
        dsp_low.process_tx_i16(&mut low, false);
        let low_out = rms(&low[2400..]);
        assert!(
            low_out < low_in * 0.15,
            "20 Hz rumble should be attenuated >16 dB: in={low_in:.1}, out={low_out:.1}"
        );

        let mut dsp_voice = SimhubDsp::new(48_000);
        let mut voice = vec![0i16; 4800]; // 100 ms of 1 kHz voice-band tone
        for (i, s) in voice.iter_mut().enumerate() {
            let t = i as f32 / 48_000.0;
            *s = (12_000.0 * (2.0 * PI * 1_000.0 * t).sin()) as i16;
        }
        let voice_in = rms(&voice[2400..]);
        dsp_voice.process_tx_i16(&mut voice, false);
        let voice_out = rms(&voice[2400..]);
        assert!(
            voice_out > voice_in * 0.95,
            "1 kHz voice tone should pass with minimal loss: in={voice_in:.1}, out={voice_out:.1}"
        );
    }

    #[test]
    fn rnnoise_suppresses_stationary_white_noise_at_48khz() {
        let mut dsp = SimhubDsp::new(48_000);
        let mut seed: u32 = 0x1234_5678;
        let mut frame = vec![0i16; 960]; // 20 ms @ 48 kHz (2 x 480 RNNoise frames)
        let mut last_in_rms = 0.0;
        let mut last_out_rms = 0.0;
        // Feed 100 frames (2.0 s) of stationary background noise (~-30 dBFS)
        // so RNNoise's recurrent noise-floor estimator fully converges.
        for _ in 0..100 {
            for s in &mut frame {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                let unit = ((seed >> 16) as i16) as f32 / 32768.0;
                *s = (unit * 1_000.0) as i16;
            }
            last_in_rms = rms(&frame);
            dsp.process_tx_i16(&mut frame, true);
            last_out_rms = rms(&frame);
        }
        assert!(
            last_out_rms < last_in_rms * 0.35,
            "RNNoise should suppress stationary noise significantly: in={last_in_rms:.1}, out={last_out_rms:.1}"
        );
    }

    #[test]
    fn ffi_handles_nulls_and_non_48k_safely() {
        unsafe {
            simhub_dsp_process_tx_i16(std::ptr::null_mut(), std::ptr::null_mut(), 0, true);
            simhub_dsp_destroy(std::ptr::null_mut());

            let ctx = simhub_dsp_create(16_000);
            let mut buf = [0i16; 320];
            simhub_dsp_process_tx_i16(ctx, buf.as_mut_ptr(), buf.len(), true);
            simhub_dsp_destroy(ctx);
        }
    }
}
