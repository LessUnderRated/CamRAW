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
Done in v0.86:
- Cat's eye collapsed into spikes at the very corner for CAT > ~1.36 (Summilux 35, Canon 50/0.95): the clip is now a
  2-D test against the two rim circles, not a radius per direction.
- Disc weights assumed a full circle: now normalised by the real shape area (blades, cat's eye, swirl, squeeze), so
  foreground coverage isn't under-counted.
- EQUIV mapping scaled the whole scene by m; now it steps back (D' = D + (m-1) S), and a subject nearer than the lens'
  closest focus goes soft instead of staying sharp with weaker blur.
- Highlight-boost onset was in pixels (export boosted lights the preview didn't): now a share of the frame.
- Tone shoulder dimmed every near-white pixel (JPEG white -> 246) and the RAW path clipped per channel before the film
  LUT: identity up to white, hue-kept just over it, whitening only far over; on both paths.
- DNGs from a GPU HDR merge carried the sensor's black / white levels (blown): the stored data's levels are written.
- HDR merge noise model came from frame 0's ISO: moved to the reference frame's gain.
- Filter ghost light gain matched to the highlight boost (72x); stale comment.
Checked and not a bug: flare positions under distortion (flare is computed at the remapped coordinate).
Open:
- Blurred foreground edge over a sharp subject: hard 50% step (folded into item 3, partial occlusion).
- Background taps reading a 32 px mip footprint can pick up the subject's colour near its edge (item 2 fills behind).
- Mid-blur pixels next to near-max blur may render nearly sharp (one gather radius per tile): to verify in the harness.
- Live viewfinder vs saved photo: RAW looks use different LUTs (live frames are ISP-processed); the 1440 editor preview
  is bilinear-scaled, so small lights there can miss the boost the export gives.
- Depth for non-4:3 photos is stretched into the 4:3 model input.
- Colour Chrome before the film LUT on JPEG, after it on RAW.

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
