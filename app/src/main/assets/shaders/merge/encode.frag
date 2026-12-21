// The merged picture as the develop takes it (HdrBurst.enc): R, G, B (the layers of GpuMerge's photo) and the mosaic (each
// site's own colour), 16-bit, black at uB0 and the sensor's white at uB0 + uRange, rounded. Written strip by strip into the
// full-size textures: uFused holds the rows from uY0.
uniform highp sampler2D uFused;    // RGBA32F strip: linear R, G, B (0..1 of the sensor range), frames used
uniform float uB0;
uniform float uRange;
uniform int uY0;
layout(location = 0) out uint oR;
layout(location = 1) out uint oG;
layout(location = 2) out uint oB;
layout(location = 3) out uint oM;
uint enc(float v) { return uint(clamp(floor(uB0 + v * uRange + 0.5), 0.0, 65535.0)); }
void main() {
    ivec2 s = ivec2(gl_FragCoord.xy);
    vec4 f = texelFetch(uFused, ivec2(s.x, s.y - uY0), 0);
    oR = enc(f.r); oG = enc(f.g); oB = enc(f.b);
    int c = uCh[(s.y & 1) * 2 + (s.x & 1)];
    oM = c == 0 ? oR : c == 1 ? oG : oB;
}
