// The difference smoothed among cells of similar colour (5x5, guided by the develop): what is left of misregistration at
// edges averages out.
uniform sampler2D uDev;
uniform sampler2D uDiff;
out vec4 o;
void main() {
    ivec2 c = ivec2(gl_FragCoord.xy); vec3 d0 = texelFetch(uDev, c, 0).rgb; vec4 s = vec4(0.0);
    for (int j = -2; j <= 2; ++j) for (int k = -2; k <= 2; ++k) {
        ivec2 m = c + ivec2(k, j);
        if (m.x < 0 || m.y < 0 || m.x >= uG.x || m.y >= uG.y) continue;
        vec3 e = texelFetch(uDev, m, 0).rgb - d0;
        s += exp(-float(j * j + k * k) / 4.5 - dot(e, e) * 60.0) * vec4(texelFetch(uDiff, m, 0).rgb, 1.0);
    }
    o = vec4(s.rgb / s.a, 1.0);
}
