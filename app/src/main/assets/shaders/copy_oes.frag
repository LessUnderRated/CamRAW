#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
// Camera frame (external OES texture) -> upright RGBA8 ring-buffer frame.
precision highp float;
uniform samplerExternalOES uCam;
uniform mat4 uTexM;     // SurfaceTexture transform (includes sensor rotation)
uniform vec2 uRes;
out vec4 o;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec2 t = (uTexM * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy;   // our row 0 = top
    o = vec4(texture(uCam, t).rgb, 1.0);
}
