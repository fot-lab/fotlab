# PLACEHOLDER — ILCE-7 II (M2) hardware-specific source set

This flavor is declared but currently excluded from all build variants (see
`variantFilter` in pmca/build.gradle.kts). To activate:

1. Remove the `if (flavors.any { it.name == "ilce7m2" }) setIgnore(true)` block.
2. Populate this directory with ILCE-7 II specific code (PTP extensions,
   model constants, capability maps).

The ILCE-7 II (M2) shares the same Exmor R CMOS as the ILCE-7 (M1) but has
a slightly different PTP profile — most logic will be shared with ilce7m1,
only model-specific overrides live here.
