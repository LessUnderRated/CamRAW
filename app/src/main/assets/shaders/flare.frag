#version 300 es
// Lens flare from the bright (above-white) energy, quarter resolution:
//  * ghosts: internal reflections mirrored through the optical centre, with per-channel dispersion and
//    a coating tint (modern multicoat -> green/magenta ghosts, single coat -> amber)
//  * halo: a ring reflection around the centre
//  * sunstar: diffraction spikes from the aperture blades (spike count = blades if even, 2x if odd),
//    stronger and longer as the lens is stopped down
//  * streak: horizontal anamorphic streak (cylindrical elements)
precision highp float;
uniform sampler2D uBright;   // above-white energy (rgb) + point sources (a), sharp, quarter res
uniform sampler2D uHBlur;    // horizontal-only blur of uBright: continuous, thin anamorphic streak
uniform sampler2D uSoft;     // the same, Gaussian-blurred: ghosts are defocused images of the source
uniform vec2 uRes;
uniform float uGhosts;       // ghost intensity 0..1
uniform float uGhostCount;   // 0..8
uniform float uHalo;         // 0..1
uniform float uCoat;         // 0 = multicoat (green/magenta), 1 = single coat (amber)
uniform float uStars;        // spike intensity (already scaled by aperture)
uniform float uStarN;        // number of spikes
uniform float uStarLen;      // spike length (uv)
uniform float uStarRot;      // radians
uniform float uStreak;       // anamorphic streak intensity
uniform float uAspect;       // width / height
out vec4 o;

const float PI = 3.14159265;

// light source energy: above-white bokeh energy + detected point sources (alpha, see bright.frag)
vec3 src(vec2 p) { vec4 b = texture(uBright, p); return b.rgb + vec3(b.a * 1.5); }
vec3 soft(vec2 p) { vec4 b = texture(uSoft, p); return b.rgb + vec3(b.a * 12.0); }
vec3 sampleChroma(vec2 uv, vec2 dir, float amt) {
    return vec3(soft(uv + dir * amt).r, soft(uv).g, soft(uv - dir * amt).b);
}

void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec3 acc = vec3(0.0);

    // ---- ghosts + halo (pseudo lens flare: sample along the line through the centre, mirrored)
    vec2 tc = 1.0 - uv;
    vec2 gv = (vec2(0.5) - tc) * 0.42;
    vec2 gdir = normalize(gv + 1e-6);
    vec3 tintA = mix(vec3(0.55, 1.0, 0.65), vec3(1.0, 0.75, 0.42), uCoat);   // greenish vs amber
    vec3 tintB = mix(vec3(0.95, 0.55, 1.0), vec3(1.0, 0.88, 0.6), uCoat);    // magenta vs warm
    for (int i = 0; i < 8; i++) {
        if (float(i) >= uGhostCount) break;
        vec2 p = tc + gv * float(i);
        if (p.x < 0.0 || p.x > 1.0 || p.y < 0.0 || p.y > 1.0) continue;
        float w = pow(1.0 - clamp(length(vec2(0.5) - p) / 0.7071, 0.0, 1.0), 8.0);
        vec3 tint = mod(float(i), 2.0) < 1.0 ? tintA : tintB;
        acc += sampleChroma(p, gdir, 0.006 + 0.003 * float(i)) * w * tint * uGhosts * 0.3;
    }
    vec2 hp = tc + gdir * 0.45;
    float hw = pow(1.0 - clamp(length(vec2(0.5) - fract(hp)) / 0.7071, 0.0, 1.0), 5.0);
    acc += sampleChroma(hp, gdir, 0.004) * hw * mix(vec3(0.7, 0.85, 1.0), vec3(1.0, 0.8, 0.55), uCoat) * uHalo * 0.12;

    // ---- sunstar spikes
    if (uStars > 0.001 && uStarN >= 2.0) {
        int n = int(uStarN + 0.5);
        float jit = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
        for (int k = 0; k < 22; k++) {
            if (k >= n) break;
            float a = uStarRot + 2.0 * PI * float(k) / float(n);
            vec2 d = vec2(cos(a), sin(a) * uAspect);
            for (int j = 0; j < 20; j++) {
                float t = (float(j) + jit) / 20.0;                    // jittered: continuous spikes, no dots
                vec2 sp = uv - d * t * uStarLen;
                acc += src(sp) * exp(-t * 5.0) * (1.0 - t) * uStars * 0.22;
            }
        }
    }

    // ---- anamorphic horizontal streak (blue)
    if (uStreak > 0.001) {
        float jit = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
        vec3 s = vec3(0.0);
        for (int j = 0; j < 64; j++) {
            float t = (float(j) + jit) / 32.0 - 1.0;              // -1..1, jittered: a continuous line
            vec4 hb = texture(uHBlur, uv + vec2(t * 0.35, 0.0));
            s += (hb.rgb + vec3(hb.a * 4.0)) * exp(-abs(t) * 5.0);
        }
        float l = dot(s, vec3(0.299, 0.587, 0.114));
        acc += vec3(0.35, 0.6, 1.0) * l * uStreak * 0.12;
    }
    o = vec4(acc, 1.0);
}
