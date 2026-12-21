// One candidate fit per column, one develop row per line: the sums the correlation needs (around mid-grey, which leaves
// the correlation unchanged and the sums precise).
#define MAX_K 81
uniform sampler2D uDev;        // develop cells, luma in alpha
uniform sampler2D uJpg;        // JPEG cells, luma in alpha
uniform vec4 uP[MAX_K];
layout(location = 0) out vec4 o0;   // n, sum a, sum b, sum ab
layout(location = 1) out vec4 o1;   // sum aa, sum bb
void main() {
    vec4 p = uP[int(gl_FragCoord.x)]; int y = int(gl_FragCoord.y);
    vec4 s = vec4(0.0); vec2 q2 = vec2(0.0); vec2 hi = vec2(uB) - 1.001;
    for (int x = 0; x < uG.x; ++x) {
        vec2 q = mapTo(vec2(float(x), float(y)), p);
        if (q.x < 0.0 || q.y < 0.0 || q.x > hi.x || q.y > hi.y) continue;
        float a = texelFetch(uDev, ivec2(x, y), 0).a - 0.5, b = bilin(uJpg, q).a - 0.5;
        s += vec4(1.0, a, b, a * b); q2 += vec2(a * a, b * b);
    }
    o0 = s; o1 = vec4(q2, 0.0, 1.0);
}
