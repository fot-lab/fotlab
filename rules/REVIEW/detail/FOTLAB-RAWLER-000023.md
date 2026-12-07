# White-balance axis survey — RawTherapee `(temp, green)` vs. our single Kelvin control; as-shot `wb_coeffs` already carries the second degree of freedom implicitly

- ID: FOTLAB-RAWLER-000023
- Status: Observation
- Priority: P2
- Created: 2026-12-07
- Owner: —
- Related: FOTLAB-RAWLER-000019 (wb_coeffs provenance — the present item adds the axis decomposition question), FOTLAB-RAWLER-000015 (WB multipliers vs. render matrices are decoupled), FOTLAB-RAWLER-000020 (as-shot neutral WB must be folded into the mosaic before LoCA, decoupled from creative WB)

> Per REVIEW principle 5, `external/RawTherapee` and `external/dnglab` are read-only references. This item records observed upstream behaviour and our own pipeline stage; it does not propose changes to upstream source.

## Background & Goal

The Studio white-balance UI exposes one knob — Kelvin (yellow↔blue). The question investigated: where do the two orthogonal white-balance axes (temperature and tint / green↔magenta) live in RawTherapee, in dnglab/rawler, and in our app; and does the as-shot `wb_coeffs` vector already encode the second axis without naming it. Purely static code reading on 2026-12-07; no files were modified by the investigation itself.

## Finding

### F1. RawTherapee: `(temperature, green)` is one `ColorTemp`, applied to the raw mosaic before demosaic

- `rtengine/simpleprocess.cc:275` builds `ColorTemp(params.wb.temperature, params.wb.green, params.wb.equal, params.wb.method, params.wb.observer)`.
- `rtengine/colortemp.h:107-111` — `getMultipliers()` is just `temp2mul(temp, green, equal, observer, ...)`.
- `rtengine/colortemp.cc:4655-4665` — the R/B multipliers are computed solely from the temperature-derived white point (`Xwb`, `Zwb`); the only green-dependent statement is `gmul /= green;` (line 4659), followed by a common `maxRGB` normalization.
- The inverse `mul2temp` (`colortemp.cc:212-224`) makes the parameterization explicit: it bisects on the **B/R ratio** to solve `temp`, then sets `green = (tmpg / tmpr) / (gmul / rmul)`, i.e. the **G/R ratio at that temperature**.
- `rtengine/rawimagesource.cc:758`, `884-893` — `RawImageSource::getImage` converts `ColorTemp` to channel multipliers (`ctemp.getMultipliers` → `wbMul2Camera`) and applies them to raw CFA data. `wbCamera2Mul` (`rawimagesource.cc:683-702`) ends with G-normalization (`rm /= gm; bm /= gm; gm = 1.0`). So the two UI axes map one-to-one onto a two-ratio multiplier space; after G-normalization the `green` knob scales **both** R/G and B/G, while `temp` primarily moves B/R.

### F2. dnglab / rawler: the same two-ratio multiplier vector, but no axis decomposition and no tint knob

- `rawler/src/rawimage.rs:222` — `wb_coeffs: [f32; 4]`; decoders normalize it to G = 1 (e.g. `decoders/arw.rs:739` `normalize_wb`).
- `rawler/src/imgop/develop.rs:133-136` — step order is `Demosaic` then `WhiteBalance`; `develop.rs:270-281` applies the multiplier vector in `map_3ch_to_rgb(&pixels, &wb, xyz2cam)` on **demosaiced** three-channel pixels (same side of demosaic as our app, opposite to RawTherapee).
- `rawler/src/dng/writer.rs:511-522` — `AsShotNeutral = 1 / wb[i]`, i.e. the DNG records the full two-ratio white point as neutral responses, with no Kelvin or tint field.
- `bin/dnglab/dnglab-lib/src/app.rs:321` and `makedng.rs:269-276` — the CLI's `--wb <R,G,B>` (mutually exclusive with `--white-xy`) only writes/overrides the `AsShotNeutral` / `AsShotWhiteXY` DNG tags; it is metadata conversion, not an orthogonal tint adjustment.
- `rawler/src/imgop/chromatic_adaption.rs` contains Bradford adaptation, but it adapts illuminant-tagged **colour matrices** to D65 (`develop.rs:250-260`); it is not a user-editable white-balance axis.

### F3. Our app: as-shot path keeps the two degrees of freedom implicitly; the Kelvin path uses only one and discards the other

- `camera_space.rs:332-340` — with `wb = None` the pipeline reuses `image.wb_coeffs` verbatim (falling back to identity only when channel 0 is NaN). The as-shot render therefore still contains whatever R/G : B/G deviation the camera recorded — two DOF, undecomposed.
- `wb.rs:284-307` + `neutral_to_multipliers` (`wb.rs:215-240`) — `wb_from_color_temp(kelvin)` computes `neutral = M(T) · XYZ_white(T)`, takes its reciprocal and anchors G = 1. For a given Kelvin the R and B multipliers are uniquely determined: a **one-dimensional curve** in the same two-ratio space. It cannot express an arbitrary (R/G, B/G) pair.
- `wb.rs:247-275` — `as_shot_color_temp_kelvin()` projects the two-ratio as-shot vector back to one temperature (inverse camera matrix + McCamy). The second DOF (the green/tint deviation) is collapsed here.
- `loaded.rs:253-257` — when `kelvin > 0`, `DevelopParams.wb` is replaced wholesale by `wb_from_color_temp(...)`; the as-shot second DOF no longer reaches the render. `StudioEngine.setWhiteBalanceKelvin` is the only white-balance control in Kotlin.

### F4. Answer to the "is R/G the hidden green axis?" question

Not `R/G` alone. The **pair** `(R/G, B/G)` in a G-normalized `wb_coeffs` is the two-dimensional WB space that RawTherapee parameterizes as `(temp, green)` (RT itself uses `B/R` for temp and `G/R` for green). Because `temp` also changes R/G and the `green` division changes both G-normalized ratios, neither single ratio is an orthogonal axis by itself. The correct statement: the as-shot vector carries both axes implicitly; dnglab never separates them, and our Kelvin UI solves only the temperature dimension and drops the other when overriding.

### F5. Implementation decision (2026-12-07, follow-up to the survey)

The shipped parameterisation keeps the signed **stops** form rather than a ratio field: `s ∈ [-4, +4]`, `0` neutral, positive redder/magenta, negative greener. The action is a parameterised 4×4 diagonal matrix `T(s) = diag(2^s, 1, 2^s, 1)` applied to the `[R,G,B,E]` WB multiplier vector before dnglab's `map_3ch_to_rgb`, so the existing post-demosaic WB pipeline is reused unchanged. `T(None)`, `T(Some(0.0))` and non-finite input are the identity; negation of `s` is the exact inverse matrix, so no separate reversal branch exists. This is the reciprocal of RawTherapee's `green` ratio (`2^s = 1/green_RT`), chosen so that a larger displayed number moves toward red, as in the common signed-tint UI convention.

Reverse-derived default: `as_shot_white_balance_axes` bisects on the **B/R ratio** of the app's own Kelvin curve (RT `mul2temp`'s invariant) and reads the remaining green axis as `s = log2((R/G)_asShot / (R/G)_KelvinBase)`. The dialog's tint switch defaults to OFF and the field shows this decoded reference value; the value reaches the native side only when the switch is engaged. With both switches on at the decoded pair, the WB multipliers reconstruct the as-shot vector instead of drifting through a McCamy estimate. This supersedes the earlier G-scaling sketch in the Recommendation below.

## Impact / Conflict

- `FOTLAB-RAWLER-000019` documents where `wb_coeffs` comes from; this item adds the missing axis-degree-of-freedom analysis and clarifies that "as-shot" is not equivalent to a Kelvin value.
- `FOTLAB-RAWLER-000020` requires as-shot neutral WB to be folded into the mosaic for LoCA, decoupled from creative WB. The present finding confirms that a Kelvin-only override cannot represent the camera's full as-shot WB; any future tint implementation must keep as-shot multipliers (including their green component) independent of the user's creative temperature.
- No existing rule is contradicted; no code changes are implied by this observation.

## Recommendation

If an orthogonal red/green (tint) control is added later, follow RawTherapee's semantics in the multiplier space: keep the existing Kelvin-derived `[R, G, B]` and scale the G component by a tint coefficient before the camera→working-space matrix (`camera_space.rs:363-380`), instead of inventing a separate colour-space transform. Preserve the as-shot multiplier vector (both DOF) on the as-shot path, and do not derive tint from `as_shot_color_temp_kelvin()`, which is one-dimensional. Any such choice is a product decision and requires human confirmation before implementation.

## Change History

- 2026-12-07 — Created from a static code survey (no repository code modified): F1 (RawTherapee `(temp, green)` in `ColorTemp`, applied to the raw mosaic pre-demosaic, with `gmul /= green` and `mul2temp`'s B/R + G/R decomposition), F2 (dnglab/rawler carries the same two-ratio multiplier vector without decomposition or tint knob; `--wb` only writes DNG AsShotNeutral tags; WB is applied post-demosaic), F3 (our as-shot path retains both DOF implicitly, Kelvin path is one-dimensional and discards the second via `as_shot_color_temp_kelvin` and the override in `loaded.rs`), F4 (correction: the hidden green axis is the pair of ratios, not R/G alone).
- 2026-12-07 — Recommendation adopted in code after the product decision was taken: `wb::apply_tint` defines the tint axis as signed stops of green-channel gain (0 neutral, positive magenta, negative green) by scaling the R and B multipliers together, so B/R — and therefore the Kelvin — is invariant. `wb::wb_override` composes it with `wb_from_color_temp` when a temperature is set, and with the **as-shot** `wb_coeffs` vector when none is, preserving the camera's second degree of freedom. The Kotlin entry is `StudioEngine.setWhiteBalance(kelvin, tint)`; both axes are develop-stage inputs and therefore part of the demosaiced-cache key.
- 2026-12-07 — Tint engagement is an explicit dialog switch rather than a sentinel value: `tint: Option<f32>` across the FFI (`null` = off). Off resets the axis and short-circuits the native adjustment (`wb::enabled_tint` collapses `null`/`Some(0.0)`/non-finite to "no adjustment"), so a neutral dialog performs no multiplier work and the as-shot path stays untouched. `Some(0.0)` is an engaged neutral, kept distinct from `null` in the cache key so only an explicit re-develop can move between them.

- 2026-12-07 — Each axis now has its **own** switch, and each short-circuits independently in Rust: `wb_override(image, kelvin: Option<f32>, tint: Option<f32>)`, with `wb::enabled_kelvin` (off / non-positive / non-finite → `None`, band-clamped otherwise) and `wb::enabled_tint`. With `kelvin = None` the temperature projection (`cct_to_xy`, matrix interpolation, `neutral_to_multipliers`) is never entered; with both `None` the function returns `None` and the pipeline keeps the as-shot `wb_coeffs` verbatim, so a dual-off render is bit-exact against the as-shot frame. `render_png`/`develop_to_png` and the uniffi bridge carry `Option<f32>` for both axes, and the Kotlin dialog exposes two independent switch+field rows (`studio_wb_kelvin_label`, `studio_wb_tint_label`); `StudioEngine.currentWhiteBalanceKelvin()` therefore returns `Float?` (`null` = off, as-shot for the title comes from `asShotWhiteBalanceKelvin()`).
- 2026-12-07 — Follow-up implementation after the product decision: tint is kept in **signed stops** but widened to ±4 (R/B gain 1/16…16, matching the multiplier clamp); `wb::TintMatrix`/`tint_matrix`/`apply_tint_matrix` make the effect a parameterised diagonal matrix that is identity when the switch is off/neutral, and `wb_override` applies it only when engaged. `as_shot_white_balance_axes` replaces the old McCamy-only Kelvin estimate with a B/R bisection plus `log2((R/G)_asShot/(R/G)_base)` so the reverse-derived pair reconstructs as-shot multipliers; the new `RawlerImageLoaded::as_shot_tint_stops()` feeds the dialog's reference field, with the tint switch defaulting OFF so the displayed value is not applied until the user engages it. Static checks only — no local build and no commit.
