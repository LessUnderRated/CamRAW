// The phone's colour at each develop cell, taken through the inverse of the film LUT, minus the develop's.
#define N 32
uniform sampler2D uDev;
uniform sampler2D uJpg;
uniform sampler2D uInv;        // the inverse LUT as a strip: blue slices along x, green down, red within a slice
uniform vec4 uP1;              // the fit
out vec4 o;
vec3 node(ivec3 c) { return texelFetch(uInv, ivec2(c.b * N + c.r, c.g), 0).rgb; }
void main() {
    ivec2 c = ivec2(gl_FragCoord.xy);
    vec3 x = clamp(bilin(uJpg, mapTo(vec2(c), uP1)).rgb, 0.0, 1.0) * float(N - 1);
    ivec3 a = min(ivec3(x), N - 2); vec3 f = x - vec3(a); vec3 s = vec3(0.0);
    for (int k = 0; k < 8; ++k) {
        ivec3 d = ivec3(k & 1, (k >> 1) & 1, k >> 2); vec3 w = mix(1.0 - f, f, vec3(d));
        s += w.x * w.y * w.z * node(a + d);
    }
    o = vec4(s - texelFetch(uDev, c, 0).rgb, 1.0);
}
