// One inverse-compositional Lucas-Kanade step per tile (BurstAlign.ica): residual of the reference against the moving
// frame (bilinear, clamped) along the current flow, with the reference's gradients and Hessian; step clamped to 1 px.
uniform sampler2D uRef;
uniform sampler2D uGrad;
uniform sampler2D uHess;
uniform sampler2D uMov;
uniform ivec2 uMovN;
uniform sampler2D uFlow;
uniform int uTs;
out vec4 o;
float bil(float x, float y) {
    float fx0 = floor(x), fy0 = floor(y); int ix = int(fx0), iy = int(fy0); float fx = x - fx0, fy = y - fy0;
    float a = px(uMov, uMovN, ix, iy), b = px(uMov, uMovN, ix + 1, iy), c = px(uMov, uMovN, ix, iy + 1), d = px(uMov, uMovN, ix + 1, iy + 1);
    float top = a + fx * (b - a), bot = c + fx * (d - c);
    return top + fy * (bot - top);
}
void main() {
    ivec2 t = ivec2(gl_FragCoord.xy);
    vec4 f = texelFetch(uFlow, t, 0);
    float rx = 0.0, ry = 0.0;
    for (int y = t.y * uTs; y < (t.y + 1) * uTs; ++y) for (int x = t.x * uTs; x < (t.x + 1) * uTs; ++x) {
        float res = texelFetch(uRef, ivec2(x, y), 0).r - bil(float(x) + f.x, float(y) + f.y);
        vec2 g = texelFetch(uGrad, ivec2(x, y), 0).rg;
        rx += g.x * res; ry += g.y * res;
    }
    vec3 hs = texelFetch(uHess, t, 0).rgb;
    float det = hs.x * hs.z - hs.y * hs.y + 1.1920929e-7;
    o = vec4(f.x + clamp((hs.z * rx - hs.y * ry) / det, -1.0, 1.0), f.y + clamp((hs.x * ry - hs.y * rx) / det, -1.0, 1.0), f.z, 1.0);
}
