// Demosaic part 2 and output (RawDevelop.develop): red and blue = green + the colour ratio (x green + ce), bilinear
// between the quads' red / blue sites and weighted by how close the green there is to this pixel's (joint bilateral
// upsampling); the local tone-map gain; colour matrix and exposure; then
//   out 0 (RGBA8): through the hue-preserving shoulder, sRGB-encoded as the CPU's 16384-step table does
//   out 1 (RGBA16F): extended sRGB, not through the shoulder (the highlights above white kept)
// Rows uY0.. of the picture (strips).
uniform sampler2D uG;          // green plane (quad)
uniform sampler2D uC;          // (g, cr, cb) after the denoise
uniform sampler2D uGain;       // local tone-map gain per quad (.r), when uLtm
uniform int uLtm;
uniform float uLtmMul;         // gl / g0 of the tone map
uniform mat3 uCcm;
uniform float uExpG;           // exposure gain
uniform vec2 uNoise;
uniform float uCe;
uniform float uWT;             // shoulder white parameter
uniform int uY0;
uniform int uOrient;           // the output turned clockwise by this (SENSOR_ORIENTATION) ...
uniform ivec2 uCropOrg;        // ... from this part of the sensor picture (the zoom crop)
uniform ivec2 uCropN;
#define SHOULDER 0.5
#define ENC_N 16384.0
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
float gainAt(ivec2 px) {
    if (uLtm == 0) return 1.0;
    vec2 f = clamp((vec2(px) - 0.5) * 0.5, vec2(0.0), vec2(uQ) - 1.0);
    ivec2 a = min(ivec2(f), uQ - 1); ivec2 b = min(a + 1, uQ - 1); vec2 t = f - vec2(a);
    float v = mix(mix(texelFetch(uGain, a, 0).r, texelFetch(uGain, ivec2(b.x, a.y), 0).r, t.x),
                  mix(texelFetch(uGain, ivec2(a.x, b.y), 0).r, texelFetch(uGain, b, 0).r, t.x), t.y);
    return v * uLtmMul;
}
float q8(float v) { float vq = floor(clamp(v, 0.0, 1.0) * ENC_N) / ENC_N; return floor(enc(vq) * 255.0 + 0.5) / 255.0; }
void main() {
    // output pixel -> sensor pixel (Bitmap.createBitmap(crop) then postRotate(uOrient), as the CPU path frames it)
    ivec2 op = ivec2(int(gl_FragCoord.x), int(gl_FragCoord.y) + uY0);
    ivec2 cp = uOrient == 90 ? ivec2(op.y, uCropN.y - 1 - op.x) : uOrient == 180 ? ivec2(uCropN.x - 1 - op.x, uCropN.y - 1 - op.y)
             : uOrient == 270 ? ivec2(uCropN.x - 1 - op.y, op.x) : op;
    ivec2 px = uCropOrg + cp;
    int x = px.x, y = px.y;
    int qw = uQ.x, qh = uQ.y;
    ivec2 sr = siteOf(pOfColour(0)), sb = siteOf(pOfColour(2));
    int yr = y - sr.y; int r0 = min(yr < 0 ? 0 : yr >> 1, qh - 1); int r1 = (yr < 0 || (yr & 1) == 0) ? r0 : min(qh - 1, r0 + 1);
    int yb = y - sb.y; int b0 = min(yb < 0 ? 0 : yb >> 1, qh - 1); int b1 = (yb < 0 || (yb & 1) == 0) ? b0 : min(qh - 1, b0 + 1);
    int xr = x - sr.x; int c0 = min(xr < 0 ? 0 : xr >> 1, qw - 1); int c1 = (xr < 0 || (xr & 1) == 0) ? c0 : min(qw - 1, c0 + 1);
    int xb = x - sb.x; int d0 = min(xb < 0 ? 0 : xb >> 1, qw - 1); int d1 = (xb < 0 || (xb & 1) == 0) ? d0 : min(qw - 1, d0 + 1);
    float gv = quadAt(uG, px);
    float gn = gainsAtPx(px).g;
    float inv = 1.0 / (16.0 * gn * gn * (uNoise.x * max(gv / gn, 0.0) + uNoise.y) + 1e-12);
    int pr = pOfColour(0), pb = pOfColour(2);
    float sw = 0.0, s = 0.0;
    for (int k = 0; k < 4; ++k) {
        ivec2 qq = ivec2((k & 1) == 0 ? c0 : c1, k < 2 ? r0 : r1);
        float d = comp(texelFetch(uG, qq, 0), pr) - gv; float wt = 1.0 / (1.0 + d * d * inv);
        sw += wt; s += wt * texelFetch(uC, qq, 0).y;
    }
    float r = gv + s / sw * (max(gv, 0.0) + uCe);
    sw = 0.0; s = 0.0;
    for (int k = 0; k < 4; ++k) {
        ivec2 qq = ivec2((k & 1) == 0 ? d0 : d1, k < 2 ? b0 : b1);
        float d = comp(texelFetch(uG, qq, 0), pb) - gv; float wt = 1.0 / (1.0 + d * d * inv);
        sw += wt; s += wt * texelFetch(uC, qq, 0).z;
    }
    float b = gv + s / sw * (max(gv, 0.0) + uCe);
    vec3 c = uCcm * vec3(r, gv, b) * (uExpG * gainAt(px));
    o1 = vec4(encX(c.r), encX(c.g), encX(c.b), 1.0);
    float mx = max(c.r, max(c.g, c.b));
    if (mx > SHOULDER) {
        float t = (mx - SHOULDER) / (1.0 - SHOULDER);
        float k = (t >= uWT ? 1.0 : SHOULDER + (1.0 - SHOULDER) * t * (1.0 + t / (uWT * uWT)) / (1.0 + t)) / mx;
        c *= k;
    }
    o0 = vec4(q8(c.r), q8(c.g), q8(c.b), 1.0);
}
