//! White-balance color-temperature helpers for the Studio UI's "Kelvin" control.
//!
//! # What rawler actually speaks (the upstream contract)
//!
//! Upstream `rawler` / `dnglab` has **no Kelvin concept at all**. White balance is
//! stored and applied exclusively as camera-space RGBE channel multipliers
//! ([`rawler::rawimage::RawImage::wb_coeffs`]), normalized so the green channel is
//! `1.0`; the develop pipeline (`calibrate`) multiplies each photosite by them and
//! then maps camera→working space with a fixed colour matrix. There is no mired
//! field, no reciprocal-temperature field anywhere in the pipeline.
//!
//! The only temperature-related data rawler carries are **per-illuminant colour
//! matrices** (`RawImage.color_matrix`: `Illuminant → XYZ→camera`). Those matrices
//! are illuminant-specific: a matrix is valid for XYZ expressed under ITS OWN
//! calibration illuminant (typically Illuminant A / 2856 K and/or D65 / 6504 K).
//!
//! # Kelvin → multipliers, the way the DNG model defines it
//!
//! To keep the multipliers consistent with the fixed matrix `calibrate` renders
//! through, we follow the Adobe DNG rule for a camera neutral at an arbitrary
//! correlated colour temperature:
//!
//! 1. white-point chromaticity of the target CCT: the **Planckian** locus below
//!    4000 K (Krystek 1985 approximation) and the **CIE daylight** locus above it
//!    (Wyszecki–Stiles) — the daylight polynomial is invalid under ~4000 K;
//! 2. when TWO colour matrices exist, interpolate them in **reciprocal-CCT** space
//!    (`g = (1/T₁ − 1/T) / (1/T₁ − 1/T₂)`, i.e. mired interpolation — the
//!    "normalized reciprocal" the colour-science standard uses); with one matrix
//!    use it unadapted at every CCT (the single-matrix DNG rule);
//! 3. the camera neutral is `neutral = M(T) · XYZ_white(T)` — each matrix applied
//!    at its own illuminant, with NO Bradford adaptation on this path (Bradford is
//!    only used by `calibrate::resolve_xyz_to_cam` to anchor the DISPLAY matrix at
//!    D65/D50);
//! 4. multipliers are the reciprocal neutral, green-normalized (`G = 1`), so they
//!    speak exactly the `wb_coeffs` convention the rest of the pipeline uses.
//!
//! # Why the previous implementation rendered black
//!
//! It applied `image.xyz_to_cam` (the RAW, usually Illuminant-A, matrix) directly
//! to a daylight white and wrote `0.0` for every non-positive channel
//! (`if c > 0.0 { 1/c } else { 0 }`). A colour matrix contains deliberately
//! negative coefficients, so an Illuminant-A matrix evaluated at a daylight white
//! yields negative camera components — two channels were multiplied by exactly
//! zero, which is a black frame rather than a colour cast.
//!
//! # The second axis: tint
//!
//! Kelvin is only one degree of freedom. The `wb_coeffs` convention is a pair of
//! ratios `(R/G, B/G)`, and the camera's as-shot vector already encodes both; the
//! Kelvin path above is a one-dimensional curve through that space (B/R picks the
//! temperature). [`apply_tint`] adds the other axis — green↔magenta — as a common
//! scale on the R and B multipliers, which is the multiplier-space form of
//! RawTherapee's `gmul /= green` and leaves `B/R` (hence the temperature)
//! invariant. See `rules/REVIEW/detail/FOTLAB-RAWLER-000023.md` for the survey
//! this parameterisation follows.

use rawler::imgop::xyz::Illuminant;
use rawler::rawimage::RawImage;

/// Supported CCT band, Kelvin. Covers every practical light source (candle ~1900 K
/// to open shade / north sky ~20000 K+). Inputs are clamped to it.
const MIN_KELVIN: f32 = 2000.0;
const MAX_KELVIN: f32 = 25000.0;

/// Supported tint band, in **stops of R/B gain relative to green** (see [`apply_tint`]).
/// ±4 stops spans the whole photographic multiplier band 1/16..16: `2^4 = 16`.
pub const MIN_TINT: f32 = -4.0;
pub const MAX_TINT: f32 = 4.0;

/// Photographic sanity band for a white-balance multiplier ratio: beyond 16:1
/// against green is not a real light source (mirrors the clamp inside
/// [`neutral_to_multipliers`], applied again after the tint is folded in).
const MULTIPLIER_MIN: f32 = 1.0 / 16.0;
const MULTIPLIER_MAX: f32 = 16.0;

/// White-point CIE xy chromaticity for a CCT `t` (Kelvin): Planckian (black-body)
/// locus below 4000 K via Krystek's 1985 formula (CIE 1960 UCS, converted to xy),
/// CIE daylight locus (Wyszecki & Stiles) from 4000 K up. The daylight polynomial
/// is only valid ~4000–25000 K. `t` is clamped to the supported band.
/// Verified against the standard illuminants: `cct_to_xy(2856)` ≈ A
/// `(0.4476, 0.4075)` and `cct_to_xy(6504)` ≈ D65 `(0.3127, 0.3290)`.
pub fn cct_to_xy(t: f32) -> (f32, f32) {
    let t = t.clamp(MIN_KELVIN, MAX_KELVIN);
    if t < 4000.0 {
        // Krystek (1985), u'v' 1960 UCS approximation of the Planckian locus,
        // 1000..15000 K, then u'v' → xy.
        let t2 = t * t;
        let up = (0.860117757 + 1.5411829e-4 * t + 1.2864121e-7 * t2)
            / (1.0 + 8.42420235e-4 * t + 7.08145163e-7 * t2);
        let vp = (0.317398726 + 4.22806245e-5 * t + 4.20481691e-8 * t2)
            / (1.0 - 2.89741816e-5 * t + 1.61456053e-7 * t2);
        // Krystek returns CIE 1960 UCS (u, v); the CIE 1931 conversion is
        // x = 3u / (2u - 8v + 4), y = 2v / (2u - 8v + 4). `denom` is that shared
        // denominator scaled by 3, so both numerators are scaled to match
        // (9u / 3D and 6v / 3D). Any other scaling puts the warm end off the
        // locus — e.g. 2856 K must land on Illuminant A (0.4476, 0.4075).
        let denom = 6.0 * up - 24.0 * vp + 12.0;
        (9.0 * up / denom, 6.0 * vp / denom)
    } else {
        let x = if t <= 7000.0 {
            -4.6070e9 / (t * t * t) + 2.9678e6 / (t * t) + 99.11 / t + 0.244063
        } else {
            -2.0064e9 / (t * t * t) + 1.9018e6 / (t * t) + 247.48 / t + 0.237040
        };
        let y = -3.0 * x * x + 2.870 * x - 0.275;
        (x, y)
    }
}

/// McCamy's approximation: CCT (Kelvin) from CIE xy chromaticity. Accurate to a few tens of Kelvin
/// across the photographic range (~2800–10000 K). Returns 0.0 on a non-positive `y` or a
/// non-finite result (callers treat 0 as "unavailable").
pub fn xy_to_cct(x: f32, y: f32) -> f32 {
    if !(y > 0.0) {
        return 0.0;
    }
    // McCamy (1992): n = (x - 0.3320) / (0.1858 - y). The denominator is
    // `0.1858 - y`, NOT `y - 0.1858` — every real white point has y > 0.1858, so
    // the correct form is negative for warm light (x > 0.3320) and yields a LOWER
    // CCT, which is the physical direction. Flipping the sign inverts warm/cool:
    // D65 (0.3127, 0.3290) then reads ~4664 K instead of ~6500 K.
    let n = (x - 0.3320) / (0.1858 - y);
    let cct = 449.0 * n * n * n + 3525.0 * n * n + 6823.3 * n + 5520.33;
    if cct.is_finite() && cct > 0.0 {
        cct
    } else {
        0.0
    }
}

/// CCT (Kelvin) of the calibration illuminant rawler tags a colour matrix with.
/// Matches the tristimulus table in rawler's `chromatic_adaption.rs` (Daylight →
/// D65 proxy, Flash → D55 proxy). `None` for illuminants rawler cannot resolve to a
/// white point — such matrices are skipped for temperature interpolation.
fn illuminant_cct(illuminant: &Illuminant) -> Option<f32> {
    Some(match illuminant {
        Illuminant::A => 2856.0,
        Illuminant::B => 4874.0,
        Illuminant::C => 6774.0,
        Illuminant::D50 => 5003.0,
        Illuminant::D55 => 5503.0,
        Illuminant::D65 => 6504.0,
        Illuminant::D75 => 7504.0,
        Illuminant::Daylight => 6500.0,
        Illuminant::Flash => 5500.0,
        _ => return None,
    })
}

/// One rawler colour matrix with the CCT of its calibration illuminant.
struct CamMatrix {
    cct: f32,
    /// RGB rows only (4th/emerald row stays zero for ordinary Bayer cameras).
    m: [[f32; 3]; 4],
}

/// Collect the raw (unadapted, illuminant-native) XYZ→camera matrices rawler
/// decoded, each tagged with its calibration CCT. Empty when the decoder supplied
/// no tagged colour matrix.
fn raw_color_matrices(image: &RawImage) -> Vec<CamMatrix> {
    let mut out = Vec::new();
    for (illuminant, flat) in &image.color_matrix {
        let Some(cct) = illuminant_cct(illuminant) else {
            continue;
        };
        if flat.len() % 3 != 0 || flat.len() / 3 == 0 || flat.len() / 3 > 4 {
            continue;
        }
        let mut m = [[0.0f32; 3]; 4];
        for (i, row) in flat.chunks_exact(3).enumerate() {
            m[i] = [row[0], row[1], row[2]];
        }
        out.push(CamMatrix { cct, m });
    }
    out.sort_by(|a, b| a.cct.partial_cmp(&b.cct).unwrap());
    out
}

/// Linearly blend two XYZ→camera matrices. The interpolation WEIGHT is computed
/// by the caller in reciprocal-CCT space.
fn blend_matrices(g: f32, lo: &[[f32; 3]; 4], hi: &[[f32; 3]; 4]) -> [[f32; 3]; 4] {
    let mut m = [[0.0f32; 3]; 4];
    for i in 0..4 {
        for j in 0..3 {
            m[i][j] = (1.0 - g) * lo[i][j] + g * hi[i][j];
        }
    }
    m
}

/// The XYZ→camera matrix valid for a target CCT, per the DNG rule: matrices at the
/// bracketing illuminants are interpolated in **mired (reciprocal-CCT) space**;
/// outside the bracket the nearest matrix is used; with a single matrix that
/// matrix is used unchanged (never Bradford-adapted on this path — a colour matrix
/// is valid at its own illuminant and that is exactly where it is evaluated).
fn matrix_for_cct(matrices: &[CamMatrix], kelvin: f32) -> Option<[[f32; 3]; 4]> {
    match matrices.len() {
        0 => None,
        1 => Some(matrices[0].m),
        _ => {
            // Bracketing pair around the target CCT.
            let hi = matrices.iter().position(|m| m.cct >= kelvin);
            let matrix = match hi {
                Some(0) => matrices[0].m,
                Some(i) if matrices[i].cct == kelvin => matrices[i].m,
                Some(i) => {
                    let (lo, hi_m) = (&matrices[i - 1], &matrices[i]);
                    // Reciprocal-temperature (mired) interpolation.
                    let g = ((1.0 / lo.cct) - (1.0 / kelvin))
                        / ((1.0 / lo.cct) - (1.0 / hi_m.cct));
                    blend_matrices(g.clamp(0.0, 1.0), &lo.m, &hi_m.m)
                }
                None => matrices[matrices.len() - 1].m,
            };
            Some(matrix)
        }
    }
}

/// White point as XYZ with `Y = 1` from CIE xy.
fn white_xyz(x: f32, y: f32) -> [f32; 3] {
    [x / y, 1.0, (1.0 - x - y) / y]
}

/// Convert a camera-space neutral (the camera's response to a white object under
/// the target light) into `wb_coeffs`-style multipliers, green-normalized.
///
/// A real colour matrix can still yield a tiny/negative component far outside its
/// calibration band; such a value is never a physical neutral, so components are
/// floored relative to the strongest channel instead of becoming a zero multiplier
/// (which is what produced the all-black frame), and the finished multipliers are
/// clamped to a photographic band. The 4th (emerald) multiplier is identity for
/// ordinary Bayer sensors.
fn neutral_to_multipliers(neutral: [f32; 4], channels: usize) -> Vec<f32> {
    let strongest = neutral[..channels]
        .iter()
        .cloned()
        .fold(f32::MIN, f32::max)
        .max(0.0);
    let floor = (strongest * 1e-3).max(1e-6);
    let safe: [f32; 4] = std::array::from_fn(|i| {
        if i < channels {
            neutral[i].max(floor)
        } else {
            1.0
        }
    });
    // Reciprocal neutral, anchored on green.
    let g_inv = 1.0 / safe[1];
    let raw: [f32; 4] = std::array::from_fn(|i| (1.0 / safe[i]) * (1.0 / g_inv));
    // Photographic sanity band: channel ratios beyond 16:1 against green are not a
    // real light source — clamp rather than emit a destabilizing gain.
    let clamp = |v: f32| v.clamp(MULTIPLIER_MIN, MULTIPLIER_MAX);
    if channels >= 4 {
        vec![clamp(raw[0]), 1.0, clamp(raw[2]), clamp(raw[3])]
    } else {
        vec![clamp(raw[0]), 1.0, clamp(raw[2]), 1.0]
    }
}

/// Bisect a temperature whose B/R ratio matches `target`, using the SAME Kelvin
/// curve the render uses. B/R falls as Kelvin rises (warm light needs more blue
/// gain, cool light more red), so a ratio above the target means the trial is too
/// warm and the lower bound moves up. Extracted so the monotonicity is testable
/// without constructing a decoder image.
fn kelvin_for_br_ratio(target: f32, ratio_at: impl Fn(f32) -> f32) -> Option<f32> {
    if !target.is_finite() || target <= 0.0 {
        return None;
    }
    let (mut lo, mut hi) = (MIN_KELVIN, MAX_KELVIN);
    for _ in 0..40 {
        let mid = (lo + hi) * 0.5;
        let ratio = ratio_at(mid);
        // Only a non-finite probe is unusable. A finite but non-positive ratio is a
        // legal "below target" signal on the decreasing curve, so it must keep the
        // bisection alive (move the upper bound down) instead of aborting the whole
        // search — aborting would turn a valid bracketing interval into "unavailable".
        if !ratio.is_finite() {
            return None;
        }
        if ratio > target {
            lo = mid;
        } else {
            hi = mid;
        }
    }
    Some((lo + hi) * 0.5)
}

/// Decompose the decoded as-shot multipliers into the two UI axes: the Kelvin
/// whose B/R matches them, and the tint stops whose R/G finishes the reconstruction.
///
/// Using B/R (RawTherapee `mul2temp`'s invariant) rather than the old inverse-matrix
/// + McCamy estimate is deliberate: applying the returned pair through
/// [`wb_from_color_temp`] and [`tint_matrix`] rebuilds the as-shot multiplier
/// vector instead of drifting to a nearby CCT. Returns `(0.0, 0.0)` when the
/// multipliers or the Kelvin curve are unusable.
pub fn as_shot_white_balance_axes(image: &RawImage) -> (f32, f32) {
    let wb = image.wb_coeffs;
    if wb.iter().any(|v| !v.is_finite() || *v == 0.0) {
        return (0.0, 0.0);
    }
    let target_br = wb[2] / wb[0];
    let Some(kelvin) = kelvin_for_br_ratio(target_br, |k| {
        let base = wb_from_color_temp(image, k);
        base[2] / base[0]
    }) else {
        return (0.0, 0.0);
    };
    let base = wb_from_color_temp(image, kelvin);
    // Use R/G (not raw R) so a decoder that did not perfectly green-normalise its
    // as-shot vector still yields the right exponent. The result is the R/B gain
    // that tint_matrix applies on top of the Kelvin base.
    let ratio = (wb[0] / wb[1]) / (base[0] / base[1]);
    let tint = if ratio > 0.0 {
        ratio.log2()
    } else {
        0.0
    };
    let tint = if tint.is_finite() { tint.clamp(MIN_TINT, MAX_TINT) } else { 0.0 };
    (kelvin, tint)
}

/// Estimated as-shot CCT (Kelvin), now the B/R-equivalent temperature from
/// [`as_shot_white_balance_axes`] so the dialog's title and its reverse-derived
/// tint value describe one consistent pair. 0.0 means unavailable.
pub fn as_shot_color_temp_kelvin(image: &RawImage) -> f32 {
    as_shot_white_balance_axes(image).0
}

/// Camera-space white-balance multipliers (RGBE order, `G = 1`) for a target CCT
/// (`kelvin`), computed with rawler's own colour matrices under the DNG rule
/// documented at the top of this module. Falls back to the raw `xyz_to_cam` field
/// when the decoder provided no illuminant-tagged matrix. The result speaks the
/// exact convention of `RawImage.wb_coeffs`, so it can be passed straight to the
/// develop pipeline as a custom `wb`.
pub fn wb_from_color_temp(image: &RawImage, kelvin: f32) -> Vec<f32> {
    let kelvin = kelvin.clamp(MIN_KELVIN, MAX_KELVIN);
    let (x, y) = cct_to_xy(kelvin);
    let white = white_xyz(x, y);

    let matrices = raw_color_matrices(image);
    let channels = image.cpp.max(3).min(4);

    // Prefer the illuminant-tagged matrices + DNG interpolation; otherwise fall
    // back to the raw field rawler populated (same no-adaptation rule).
    let matrix = matrix_for_cct(&matrices, kelvin).unwrap_or(image.xyz_to_cam);

    let mut neutral = [0.0f32; 4];
    for i in 0..channels {
        for j in 0..3 {
            neutral[i] += matrix[i][j] * white[j];
        }
    }
    if !neutral[..channels].iter().all(|v| v.is_finite()) {
        // Degenerate matrix: neutral multipliers are the only non-destructive answer.
        return vec![1.0, 1.0, 1.0, 1.0];
    }
    neutral_to_multipliers(neutral, channels)
}

/// 4×4 diagonal **tint action matrix** in RGBE multiplier order.
///
/// R and B share one factor, G and the 4th (emerald) component stay at 1, so the
/// matrix moves only the green↔magenta degree of freedom and never touches B/R
/// (the temperature axis). [`tint_matrix`] returns the identity when the switch
/// is off or the entered value is neutral — the matrix itself is the short-circuit.
pub type TintMatrix = [[f32; 4]; 4];

const IDENTITY_TINT_MATRIX: TintMatrix = [
    [1.0, 0.0, 0.0, 0.0],
    [0.0, 1.0, 0.0, 0.0],
    [0.0, 0.0, 1.0, 0.0],
    [0.0, 0.0, 0.0, 1.0],
];

/// Resolve the dialog's tint switch into its action matrix.
///
/// `None` (switch off), `Some(0.0)` (neutral) and non-finite input all produce the
/// identity, so a render that asks for no tint never even enters the multiply.
/// A finite non-zero value is clamped to ±4 stops and becomes `diag(2^s, 1, 2^s, 1)`.
/// Positive `s` raises R and B relative to G → magenta/redder; negative `s` is
/// its exact inverse (`diag(2^-s, …)`), so no separate "reverse" branch exists.
pub fn tint_matrix(tint: Option<f32>) -> TintMatrix {
    let Some(stops) = enabled_tint(tint) else {
        return IDENTITY_TINT_MATRIX;
    };
    let factor = 2.0f32.powf(stops).clamp(MULTIPLIER_MIN, MULTIPLIER_MAX);
    [
        [factor, 0.0, 0.0, 0.0],
        [0.0, 1.0, 0.0, 0.0],
        [0.0, 0.0, factor, 0.0],
        [0.0, 0.0, 0.0, 1.0],
    ]
}

/// Multiply a multiplier vector by a tint action matrix, holding every result
/// inside the photographic 1/16..16 band.
pub fn apply_tint_matrix(wb: &[f32], matrix: &TintMatrix) -> Vec<f32> {
    let mut out = [1.0f32; 4];
    for (i, slot) in out.iter_mut().enumerate() {
        *slot = (0..4)
            .fold(0.0f32, |sum, j| sum + matrix[i][j] * wb.get(j).copied().unwrap_or(1.0))
            .clamp(MULTIPLIER_MIN, MULTIPLIER_MAX);
    }
    out.to_vec()
}

/// The **second white-balance axis**, orthogonal to [`wb_from_color_temp`].
///
/// Kelvin fixes the blue/red (yellow↔blue) axis: it drives the B/R ratio of the
/// multiplier vector. Tint is the remaining degree of freedom — green↔magenta —
/// expressed in signed stops applied as `diag(2^s, 1, 2^s, 1)`:
///
/// * `s = 0` → neutral (identity, bit-exact);
/// * `s > 0` → magenta/redder: R and B gains rise while G stays 1;
/// * `s < 0` → greener: the exact inverse, `2^-s`.
///
/// Scaling R and B by the **same** factor leaves `B/R` untouched. Since the
/// temperature axis is a curve in `B/R` (RawTherapee's `mul2temp` bisects on it),
/// tint cannot change the temperature the vector represents — the two controls
/// are independent by construction. This is the multiplier-space form of
/// RawTherapee's `gmul /= green` after its `maxRGB` normalisation, with our sign
/// convention the reciprocal of RT's ratio (`2^s = 1 / green_RT`); see
/// `rules/REVIEW/detail/FOTLAB-RAWLER-000023.md` (F1, Recommendation).
pub fn apply_tint(wb: &[f32], tint: f32) -> Vec<f32> {
    // Neutral/non-finite keeps the old bit-exact path: no matrix multiply, no clamp.
    let stops = if tint.is_finite() { tint.clamp(MIN_TINT, MAX_TINT) } else { 0.0 };
    if stops == 0.0 {
        let mut out = wb.to_vec();
        if out.len() < 4 {
            out.resize(4, 1.0);
        }
        return out;
    }
    apply_tint_matrix(wb, &tint_matrix(Some(stops)))
}

/// Resolve the dialog's tint switch into an adjustment, or `None` for "disabled".
///
/// `None` (switch off) and `Some(0.0)` (switch on at neutral) both mean "no adjustment", so the
/// caller can short-circuit before touching the multiplier vector. A non-finite value is treated
/// as neutral rather than poisoning the render, and the band is clamped once here so the rest of
/// the path only ever sees a usable number.
fn enabled_tint(tint: Option<f32>) -> Option<f32> {
    tint.map(|t| if t.is_finite() { t.clamp(MIN_TINT, MAX_TINT) } else { 0.0 })
        .filter(|t| *t != 0.0)
}

/// Resolve the dialog's temperature switch into a target, or `None` for "disabled".
///
/// `None` (switch off) is the reset. A non-positive or non-finite entry cannot name a temperature,
/// so it is also treated as off — the as-shot path — rather than being clamped up to the band.
/// The band is clamped once here so the rest of the path only ever sees a usable number, mirroring
/// [`enabled_tint`].
fn enabled_kelvin(kelvin: Option<f32>) -> Option<f32> {
    kelvin
        .filter(|k| k.is_finite() && *k > 0.0)
        .map(|k| k.clamp(MIN_KELVIN, MAX_KELVIN))
}

/// Resolve the develop-stage white-balance override from the two UI axes.
///
/// Each argument is that axis's **own switch**, and each short-circuits independently:
///
/// * `kelvin` — `None` (switch off) means no temperature computation at all: `cct_to_xy`, the
///   matrix interpolation and `neutral_to_multipliers` are all skipped. A non-positive or
///   non-finite value is normalised to `None` (as-shot) instead of being clamped up to the band.
/// * `tint` — `None` (switch off) means no green-axis work; `Some(0.0)` is likewise "no
///   adjustment" (see [`enabled_tint`]).
///
/// * both off → `None`: the pipeline keeps rawler's as-shot `wb_coeffs` verbatim, so the as-shot
///   render is bit-exact and carries both degrees of freedom the camera recorded
///   (FOTLAB-RAWLER-000023 F3).
/// * Kelvin on → the temperature curve, [`wb_from_color_temp`]; tint on top of it if it is on too.
/// * Kelvin off + tint on → the as-shot multiplier vector is the base; tint moves only its green
///   axis. This is the one path where the as-shot second degree of freedom survives untouched
///   (the survey's "preserve the as-shot multiplier vector" requirement): tint is applied to the
///   camera's own ratios instead of being re-derived from a 1-D CCT, which would round-trip and
///   perturb them.
///
/// The result is `None` only when both switches are off, so a neutral dialog is a genuine no-op
/// rather than an identity multiplier vector.
pub fn wb_override(image: &RawImage, kelvin: Option<f32>, tint: Option<f32>) -> Option<Vec<f32>> {
    // Each axis short-circuits on its own switch. A non-positive / non-finite Kelvin is not a
    // usable target and is treated as switch-off rather than being clamped up to 2000 K.
    let kelvin = enabled_kelvin(kelvin);
    let tint = enabled_tint(tint);
    if kelvin.is_none() && tint.is_none() {
        return None;
    }
    let base: Vec<f32> = match kelvin {
        Some(k) => wb_from_color_temp(image, k),
        None if image.wb_coeffs[0].is_nan() => {
            // Same fallback `to_camera_space` uses for an absent as-shot vector.
            vec![1.0, 1.0, 1.0, 1.0]
        }
        None => image.wb_coeffs.to_vec(),
    };
    Some(match tint {
        // The action matrix is the whole adjustment: no tint means no matrix multiply.
        Some(t) => apply_tint_matrix(&base, &tint_matrix(Some(t))),
        None => base,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn planckian_2856_matches_illuminant_a() {
        let (x, y) = cct_to_xy(2856.0);
        assert!((x - 0.44757).abs() < 2e-3, "x = {x}");
        assert!((y - 0.40745).abs() < 2e-3, "y = {y}");
    }

    #[test]
    fn d65_maps_to_d65_xy() {
        let (x, y) = cct_to_xy(6504.0);
        assert!((x - 0.31271).abs() < 1e-3, "x = {x}");
        assert!((y - 0.32902).abs() < 1e-3, "y = {y}");
    }

    #[test]
    fn d50_maps_to_d50_xy() {
        let (x, y) = cct_to_xy(5003.0);
        assert!((x - 0.34570).abs() < 2e-3, "x = {x}");
        assert!((y - 0.35850).abs() < 2e-3, "y = {y}");
    }

    #[test]
    fn daylight_round_trips() {
        for t in [4000.0, 4500.0, 5500.0, 6504.0, 9000.0] {
            let (x, y) = cct_to_xy(t);
            let back = xy_to_cct(x, y);
            assert!((back - t).abs() / t < 0.05, "t = {t}, back = {back}");
        }
    }

    #[test]
    fn planckian_round_trips() {
        for t in [2000.0, 2500.0, 3000.0, 3500.0] {
            let (x, y) = cct_to_xy(t);
            let back = xy_to_cct(x, y);
            assert!((back - t).abs() / t < 0.06, "t = {t}, back = {back}");
        }
    }

    #[test]
    fn non_positive_y_is_unavailable() {
        assert_eq!(xy_to_cct(0.3, 0.0), 0.0);
    }

    #[test]
    fn mired_interpolation_at_anchors_equals_anchor_matrix() {
        // Identity at 2856 K, 2x identity-ish scale at 6504 K: at the anchor CCTs
        // the resolved matrix must equal the corresponding anchor exactly.
        let id = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0], [0.0; 3]];
        let scaled = [[2.0, 0.0, 0.0], [0.0, 2.0, 0.0], [0.0, 0.0, 2.0], [0.0; 3]];
        let matrices = vec![
            CamMatrix { cct: 2856.0, m: id },
            CamMatrix { cct: 6504.0, m: scaled },
        ];
        let at_a = matrix_for_cct(&matrices, 2856.0).unwrap();
        let at_d65 = matrix_for_cct(&matrices, 6504.0).unwrap();
        assert_eq!(at_a, id);
        assert_eq!(at_d65, scaled);
        // Midpoint (in mired space) is a strict convex blend.
        let mid = matrix_for_cct(&matrices, 4000.0).unwrap();
        assert!(mid[0][0] > 1.0 && mid[0][0] < 2.0);
        assert_eq!(mid[1][1], mid[0][0]);
    }

    #[test]
    fn single_matrix_is_used_unadapted() {
        let id = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0], [0.0; 3]];
        let matrices = vec![CamMatrix { cct: 2856.0, m: id }];
        assert_eq!(matrix_for_cct(&matrices, 10000.0).unwrap(), id);
    }

    #[test]
    fn multipliers_are_finite_green_anchored_and_never_black() {
        // Deliberately awkward "neutral" with a negative and a tiny component: the
        // old code emitted exact zeros here. Nothing may be zero/non-finite now.
        let m = neutral_to_multipliers([0.8, 0.5, -0.1, 1.0], 3);
        assert_eq!(m.len(), 4);
        assert_eq!(m[1], 1.0, "green anchored: {m:?}");
        for v in &m {
            assert!(v.is_finite() && *v > 0.0, "non-positive multiplier: {m:?}");
        }
    }

    #[test]
    fn warmer_light_asks_for_more_red_than_blue_gain() {
        // With an identity camera, white XYZ always has X > Z under warm light, so
        // the red neutral exceeds the blue one and its gain is smaller: warming
        // reduces red gain relative to blue (the physical direction of WB).
        let warm = {
            let (x, y) = cct_to_xy(2856.0);
            let w = white_xyz(x, y);
            neutral_to_multipliers([w[0], w[1], w[2], 1.0], 3)
        };
        let cool = {
            let (x, y) = cct_to_xy(9000.0);
            let w = white_xyz(x, y);
            neutral_to_multipliers([w[0], w[1], w[2], 1.0], 3)
        };
        assert!(warm[0] < warm[2], "warm: red gain {warm:?}");
        assert!(cool[0] > cool[2], "cool: red gain {cool:?}");
    }

    #[test]
    fn tint_zero_is_the_identity_vector() {
        let wb = [2.0f32, 1.0, 0.5, 1.0];
        assert_eq!(apply_tint(&wb, 0.0), wb.to_vec());
        // Non-finite input degrades to neutral instead of poisoning the render.
        assert_eq!(apply_tint(&wb, f32::NAN), wb.to_vec());
        assert_eq!(apply_tint(&wb, f32::INFINITY), wb.to_vec());
    }

    #[test]
    fn tint_moves_only_the_green_axis_and_leaves_b_over_r_untouched() {
        // This is the orthogonality contract: the temperature axis lives in B/R, so a
        // tint must not be able to change it. +1 stop is a factor of two on R and B.
        let wb = [2.0f32, 1.0, 0.5, 1.0];
        let magenta = apply_tint(&wb, 1.0);
        assert!((magenta[0] - 4.0).abs() < 1e-6, "{magenta:?}");
        assert_eq!(magenta[1], 1.0);
        assert!((magenta[2] - 1.0).abs() < 1e-6, "{magenta:?}");
        assert_eq!(magenta[3], 1.0, "the emerald component is not a white point");

        let green = apply_tint(&wb, -1.0);
        assert!((green[0] - 1.0).abs() < 1e-6, "{green:?}");
        assert!((green[2] - 0.25).abs() < 1e-6, "{green:?}");

        let ratio = |v: &[f32]| v[2] / v[0];
        assert!((ratio(&wb) - ratio(&magenta)).abs() < 1e-6);
        assert!((ratio(&wb) - ratio(&green)).abs() < 1e-6);
    }

    #[test]
    fn positive_tint_is_magenta_negative_is_green() {
        // Magenta = less green gain relative to R/B => both R and B multipliers rise.
        let wb = [1.0f32, 1.0, 1.0, 1.0];
        let magenta = apply_tint(&wb, 0.5);
        let green = apply_tint(&wb, -0.5);
        assert!(magenta[0] > 1.0 && magenta[2] > 1.0, "{magenta:?}");
        assert!(green[0] < 1.0 && green[2] < 1.0, "{green:?}");
        assert_eq!(magenta[1], 1.0);
        assert_eq!(green[1], 1.0);
    }

    #[test]
    fn tint_is_clamped_to_its_documented_band() {
        let wb = [1.0f32, 1.0, 1.0, 1.0];
        let hot = apply_tint(&wb, 99.0);
        let cold = apply_tint(&wb, -99.0);
        assert_eq!(hot, apply_tint(&wb, MAX_TINT));
        assert_eq!(cold, apply_tint(&wb, MIN_TINT));
        for m in hot.iter().chain(cold.iter()) {
            assert!(*m >= MULTIPLIER_MIN && *m <= MULTIPLIER_MAX, "{m}");
        }
    }

    #[test]
    fn tint_switch_off_and_neutral_mean_no_adjustment() {
        // The switch is the reset: off (None), on-at-zero and a non-finite entry all collapse to
        // "no adjustment", which is what lets the caller skip the whole tint path.
        assert_eq!(enabled_tint(None), None);
        assert_eq!(enabled_tint(Some(0.0)), None);
        assert_eq!(enabled_tint(Some(f32::NAN)), None);
        assert_eq!(enabled_tint(Some(f32::INFINITY)), None);
        assert_eq!(enabled_tint(Some(-0.5)), Some(-0.5));
        assert_eq!(enabled_tint(Some(99.0)), Some(MAX_TINT));
        assert_eq!(enabled_tint(Some(-99.0)), Some(MIN_TINT));
    }

    #[test]
    fn tint_matrix_is_the_short_circuit_and_its_positive_negative_are_inverses() {
        let wb = [2.0f32, 1.0, 0.5, 1.0];
        assert_eq!(tint_matrix(None), IDENTITY_TINT_MATRIX);
        assert_eq!(tint_matrix(Some(0.0)), IDENTITY_TINT_MATRIX);
        assert_eq!(tint_matrix(Some(f32::NAN)), IDENTITY_TINT_MATRIX);

        let plus = apply_tint_matrix(&wb, &tint_matrix(Some(1.5)));
        let minus = apply_tint_matrix(&wb, &tint_matrix(Some(-1.5)));
        // The reverse of a tint is just the negated stop count; no extra branch.
        let back = apply_tint_matrix(&plus, &tint_matrix(Some(-1.5)));
        for (a, b) in wb.iter().zip(back.iter()) {
            assert!((a - b).abs() < 1e-5, "{wb:?} -> {plus:?} -> {back:?}");
        }
        assert!(plus[0] > wb[0] && minus[0] < wb[0]);
        assert!((plus[2] / plus[0] - wb[2] / wb[0]).abs() < 1e-6);
    }

    #[test]
    fn full_tint_band_reaches_the_photographic_multiplier_limits() {
        let wb = [1.0f32, 1.0, 1.0, 1.0];
        assert_eq!(apply_tint(&wb, MAX_TINT), vec![16.0, 1.0, 16.0, 1.0]);
        assert_eq!(apply_tint(&wb, MIN_TINT), vec![0.0625, 1.0, 0.0625, 1.0]);
    }

    #[test]
    fn br_bisection_tracks_a_decreasing_ratio_curve() {
        // Mirrors the real Kelvin curve qualitatively: warm (low K) has a larger B/R,
        // and the ratio stays positive across the whole supported band.
        let ratio = |k: f32| 4.0 - k / 10_000.0;
        let target = 4.0 - 6500.0 / 10_000.0;
        let found = kelvin_for_br_ratio(target, ratio).unwrap();
        assert!((found - 6500.0).abs() < 1.0, "{found}");
        assert_eq!(kelvin_for_br_ratio(-1.0, ratio), None);
    }

    #[test]
    fn br_bisection_converges_on_a_realistic_kelvin_curve_shape() {
        // Curve shape closer to the production one: steep near the warm end,
        // flattening out towards the cool end, still strictly positive in band.
        let ratio = |k: f32| 3.0 + 1.0 / (k / 1000.0);
        let target = 3.0 + 1.0 / 6.5;
        let found = kelvin_for_br_ratio(target, ratio).unwrap();
        assert!((found - 6500.0).abs() < 1.0, "{found}");
        // A target below the whole curve is unreachable: the search walks to the
        // cool end of the band instead of failing.
        let low = kelvin_for_br_ratio(1.0, ratio).unwrap();
        assert!(low >= MAX_KELVIN - 1.0, "{low}");
    }

    #[test]
    fn br_bisection_rejects_non_finite_curves() {
        let nan_curve = |_k: f32| f32::NAN;
        assert_eq!(kelvin_for_br_ratio(2.0, nan_curve), None);
        let inf_curve = |_k: f32| f32::INFINITY;
        assert_eq!(kelvin_for_br_ratio(2.0, inf_curve), None);
        assert_eq!(kelvin_for_br_ratio(f32::NAN, |k: f32| 4.0 - k / 10_000.0), None);
    }

    #[test]
    fn kelvin_switch_off_and_unusable_entries_mean_as_shot() {
        // The temperature switch is independent of the tint one and is the only way to say
        // "as-shot": off, zero, negative and non-finite are all switch-off, never a clamp to the
        // bottom of the band (which would render a 2000 K image instead of the camera's own WB).
        assert_eq!(enabled_kelvin(None), None);
        assert_eq!(enabled_kelvin(Some(0.0)), None);
        assert_eq!(enabled_kelvin(Some(-1.0)), None);
        assert_eq!(enabled_kelvin(Some(f32::NAN)), None);
        assert_eq!(enabled_kelvin(Some(f32::INFINITY)), None);
        assert_eq!(enabled_kelvin(Some(3200.0)), Some(3200.0));
        assert_eq!(enabled_kelvin(Some(1.0)), Some(MIN_KELVIN));
        assert_eq!(enabled_kelvin(Some(1.0e9)), Some(MAX_KELVIN));
    }

    #[test]
    fn a_short_vector_is_padded_to_rgbe() {
        // as-shot vectors are 4 components today, but the helper must not index a
        // 3-component slice out of bounds if one ever arrives.
        let padded = apply_tint(&[2.0f32, 1.0, 0.5], 0.0);
        assert_eq!(padded, vec![2.0, 1.0, 0.5, 1.0]);
    }
}
