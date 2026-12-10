// BURST ALIGNMENT on the GPU (GpuAlign.kt; tools/harness/align.html runs the same passes in WebGL2 and compares with
// the CPU aligner, BurstAlign, which these passes reproduce): greys, pyramids, block matching, inverse-compositional
// Lucas-Kanade, coarse-to-fine transfer, 3x3 median. Planes are R32F; flows are RGBA32F per tile (dx, dy, cost, 0).
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2DArray;

float px(sampler2D t, ivec2 n, int x, int y) { return texelFetch(t, clamp(ivec2(x, y), ivec2(0), n - 1), 0).r; }   // Plane[x, y]
float rnd(float v) { return floor(v + 0.5); }                                                                     // Kotlin roundToInt
