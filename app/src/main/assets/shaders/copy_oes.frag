#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
// Camera frame (external OES texture) -> upright RGBA8 ring-buffer frame, with lens-switch smoothing:
// spatial alignment (uShift), photometric matching (uGain) and a short crossfade from the last frame of
// the previous lens (uOld/uOldMix), each faded out over time (seamless-zoom approach).
precision highp float;
uniform samplerExternalOES uCam;
uniform mat4 uTexM;     // SurfaceTexture transform (includes sensor rotation)
uniform vec2 uRes;
uniform vec3 uGain;     // per-channel photometric gain (1 = none)
uniform vec2 uShift;    // alignment shift in upright uv (0 = none)
uniform sampler2D uOld; // previous lens' last frame (upright, row 0 = top)
uniform float uOldMix;  // 0 = new frame only
uniform float uOldScale; // zoom now / zoom when frozen (frozen frame keeps following the zoom)
out vec4 o;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec2 su = clamp(uv + uShift, 0.0, 1.0);
    vec2 t = (uTexM * vec4(su.x, 1.0 - su.y, 0.0, 1.0)).xy;   // our row 0 = top
    vec3 c = texture(uCam, t).rgb * uGain;
    if (uOldMix > 0.0) c = mix(c, texture(uOld, clamp((uv - 0.5) / max(uOldScale, 0.05) + 0.5, 0.0, 1.0)).rgb, uOldMix);
    o = vec4(c, 1.0);
}
