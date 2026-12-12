#version 300 es
// Plain resample of a 2D texture (ring frame -> small depth-input frame, or passthrough to the screen).
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uRes;
uniform float uFlipY;   // 1 when drawing to the window (GL origin bottom-left)
uniform float uExposure; // stops (the camera's EV dial, on the viewfinder without a lens' processing); unset 0 = none
out vec4 o;

// Soft transparent edges when drawing to the camera screen (window origin is bottom-left).
uniform vec2 uFade;      // (bottom, top) fade heights as a fraction of the view; 0 = none
float edgeAlpha() {
    float y = gl_FragCoord.y / uRes.y;
    float a = 1.0;
    if (uFade.x > 0.0) a *= smoothstep(0.0, uFade.x, y);
    if (uFade.y > 0.0) a *= smoothstep(0.0, uFade.y, 1.0 - y);
    return a;
}
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
    float ea = edgeAlpha();
    vec3 c = texture(uSrc, uv).rgb;
    if (uExposure != 0.0) {
        vec3 l = mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)) * exp2(uExposure);
        l = clamp(l, 0.0, 1.0);
        c = mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, l));
    }
    o = vec4(c * ea, ea);
}
