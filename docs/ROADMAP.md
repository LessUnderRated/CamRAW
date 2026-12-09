# CamRaw roadmap (from the Dec 2026 survey of comparable tools + code audit)

Each item: what, how in this codebase, effort (S / M / L), how it's verified.
Sources: Wadhwa et al. 2018 (Pixel portrait), Adobe Lens Blur, Jimenez 2014 (CoD DoF), MPIB (ECCV 2022),
Dr.Bokeh (CVPR 2024), Unreal Cinematic DOF, DXOMARK bokeh criteria, Project Indigo, Halide Mark III, Kino,
Dehancer / FilmConvert / Yedlin, myLightMeter / LuMe.

Already in place (checked in the code, not gaps): grain put back where the blur removed it (v0.37, measured sensor
noise), a sharp focus band (FOCUS RANGE) with CoC in disparity, scatter-as-gather coverage so the sharp subject
doesn't bleed into the background, mip-prefiltered taps with exact-mean mips, light-source detection with highlight
re-expansion.

## Phase 0 - correctness (from the code audit)
To be filled with the audit's confirmed findings; fixed first.

## Phase 1 - bokeh quality (largest visible impact)
1. **Fine-edge matte (hair, fly-aways)** - M. Guided-filter alpha matte (He et al.) on the full-res photo in a band
   around depth discontinuities (prep pass), CoC blended through the matte, sharp subject composited over the blurred
   background with it. Verify: hair crops on real photos, before/after.
2. **Background fill behind the subject** - S/M. Push-pull fill (exact-mean mips) of background colour under the
   foreground mask, read by background taps near the subject edge. Removes the dark/smeared rim at the edge.
3. **Foreground partial occlusion** - M. Blurred foreground composited over the filled background with gathered alpha
   (Jimenez / MPIB): a blurred object in front becomes see-through at its edge. Verify: 'lights' foreground row, photo.
4. **Bright lights scattered as sprites** - M. Top-N small lights (FlareSources already finds them) drawn as instanced
   quads with the aperture mask (blades, cat's eye, rim, onion, LoCA) and removed from the gather: clean, noise-free
   bokeh balls; onion rings and soap-bubble rims become visible at normal tap counts.
5. **Depth brush** - M. DEPTH tab: paint near / far / in-focus into the depth map (glass, reflections, thin objects),
   with undo. Lightroom and Focos both ship this.
6. **Live temporal stability** - S. EMA on focus distance and CoC scale, depth blend with a gyro-triggered reset.

## Phase 2 - shooting tools
7. **Focus peaking + loupe + manual focus scale** - M. Edge detect on the camera frame in LiveRenderer; long-throw
   focus dial; LENS_FOCUS_DISTANCE shown with the SIMULATED lens' depth of field / hyperfocal.
8. **Waveform / RGB parade** in the meter card - S.
9. **Aspect crops (3:2, 1:1, 65:24) + level** (gyro) - S.
10. **White balance**: temperature / tint and grey-card pick, capture + editor - M.

## Phase 3 - capture modes (reuse the burst pipeline)
11. **Long exposure / ND simulation** - M. Average (or max for light trails) aligned frames; tripod detection via gyro.
12. **Night / astro** with longer frames when steady - M.
13. **Exposure + focus bracketing, intervalometer** - S/M.
14. **Multi-frame super-resolution zoom** (handheld, 2x+) - L. Kernel regression already does sub-pixel accumulation.

## Phase 4 - output and look
15. **Ultra HDR output** (JPEG_R gain map, Bitmap.setGainmap on API 34+) from the linear develop - M.
16. **Local tone mapping with a strength slider** (LIGHT tab) - M.
17. **Film texture**: thresholded red halation, grain tied to density and film format, optional print-density model - M.
18. **Recipes**: save / load / share preset JSON, applied non-destructively (RAW kept) - S.
19. **16-bit merged DNG for HDR** with vignette / distortion opcodes and noise profile - M.

## Phase 5 - meter extras
20. Film stock presets with reciprocity, ND / filter factors, zone placement (spot on Zone III / VII), logbook - S/M.

## Order
Sprint 1: Phase 0, items 2, 3, 4, 6. Sprint 2: 1, 5, 7. Sprint 3: 15, 16, 17. Then by request.
