// node tools/harness/encode.js : GpuMerge.fuseOnGpu's encode and rowsum passes (WebGL2) - strips of a known fused picture into
// the full-size R16UI array + mosaic, checked against HdrBurst.enc
const { chromium } = require('playwright');
const fs = require('fs'), path = require('path');
const S = path.resolve(__dirname, '../../app/src/main/assets/shaders'); const rd = f => fs.readFileSync(path.join(S, f), 'utf8');
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader'] });
  const pg = await b.newPage(); await pg.setContent('<canvas></canvas>'); const c = '#version 300 es\n' + rd('merge/common.glsl') + '\n';
  console.log(JSON.stringify(await pg.evaluate(({vs, enc, row}) => {
    const gl = document.querySelector('canvas').getContext('webgl2'); gl.getExtension('EXT_color_buffer_float');
    const prog = f => { const p = gl.createProgram(); for (const [t, q] of [[gl.VERTEX_SHADER, vs], [gl.FRAGMENT_SHADER, f]]) { const h = gl.createShader(t); gl.shaderSource(h, q); gl.compileShader(h); gl.attachShader(p, h); } gl.linkProgram(p); if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw gl.getProgramInfoLog(p); return p; };
    const E = prog(enc), R = prog(row), W = 64, H = 100, ST = 32, B0 = 4096, RG = 57344, ch = [1, 0, 2, 1];
    const tex = (w, h, f, tgt = gl.TEXTURE_2D, n = 0) => { const t = gl.createTexture(); gl.bindTexture(tgt, t); n ? gl.texStorage3D(tgt, 1, f, w, h, n) : gl.texStorage2D(tgt, 1, f, w, h); gl.texParameteri(tgt, gl.TEXTURE_MIN_FILTER, gl.NEAREST); gl.texParameteri(tgt, gl.TEXTURE_MAG_FILTER, gl.NEAREST); return t; };
    const rgb = tex(W, H, gl.R16UI, gl.TEXTURE_2D_ARRAY, 3), mos = tex(W, H, gl.R16UI), fu = tex(W, ST, gl.RGBA32F), rs = tex(1, H, gl.R32F), f1 = gl.createFramebuffer(), f2 = gl.createFramebuffer();
    const src = new Float32Array(W * H * 4); for (let i = 0; i < src.length; i++) src[i] = (i * 7919 % 10007) / 10007 * 1.3 - 0.1;
    const L = (p, n) => gl.getUniformLocation(p, n), C = gl.COLOR_ATTACHMENT0;
    for (let y0 = 0; y0 < H; y0 += ST) { const rows = Math.min(ST, H - y0);
      gl.activeTexture(gl.TEXTURE3); gl.bindTexture(gl.TEXTURE_2D, fu); gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, W, rows, gl.RGBA, gl.FLOAT, src.subarray(y0 * W * 4, (y0 + rows) * W * 4));
      gl.bindFramebuffer(gl.FRAMEBUFFER, f1); for (let k = 0; k < 3; k++) gl.framebufferTextureLayer(gl.FRAMEBUFFER, C + k, rgb, 0, k); gl.framebufferTexture2D(gl.FRAMEBUFFER, C + 3, gl.TEXTURE_2D, mos, 0); gl.drawBuffers([C, C + 1, C + 2, C + 3]);
      gl.useProgram(E); gl.uniform1i(L(E, 'uFused'), 3); gl.uniform1f(L(E, 'uB0'), B0); gl.uniform1f(L(E, 'uRange'), RG); gl.uniform1i(L(E, 'uY0'), y0); gl.uniform4i(L(E, 'uCh'), ...ch); gl.viewport(0, y0, W, rows); gl.drawArrays(gl.TRIANGLES, 0, 3);
      gl.bindFramebuffer(gl.FRAMEBUFFER, f2); gl.framebufferTexture2D(gl.FRAMEBUFFER, C, gl.TEXTURE_2D, rs, 0); gl.useProgram(R); gl.uniform1i(L(R, 'uFused'), 3); gl.uniform1i(L(R, 'uW'), W); gl.uniform1i(L(R, 'uY0'), y0); gl.viewport(0, y0, 1, rows); gl.drawArrays(gl.TRIANGLES, 0, 3); }
    const sum = new Float32Array(H * 4); gl.readPixels(0, 0, 1, H, gl.RGBA, gl.FLOAT, sum);
    const e = v => Math.min(65535, Math.max(0, Math.floor(Math.fround(B0 + Math.fround(v * RG)) + 0.5))); const bad = [0, 0, 0, 0]; let worst = 0, rowErr = 0;
    gl.bindFramebuffer(gl.FRAMEBUFFER, f2); const a = new Uint32Array(W * H * 4);
    for (let k = 0; k < 4; k++) { if (k < 3) gl.framebufferTextureLayer(gl.FRAMEBUFFER, C, rgb, 0, k); else gl.framebufferTexture2D(gl.FRAMEBUFFER, C, gl.TEXTURE_2D, mos, 0);
      gl.readPixels(0, 0, W, H, gl.RGBA_INTEGER, gl.UNSIGNED_INT, a);
      for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) { const i = y * W + x, c = k < 3 ? k : ch[(y & 1) * 2 + (x & 1)], d = Math.abs(a[i * 4] - e(src[i * 4 + c])); if (d > 1) bad[k]++; worst = Math.max(worst, d); } }
    for (let y = 0; y < H; y++) { let s = 0; for (let x = 0; x < W; x++) s += src[(y * W + x) * 4 + 3]; rowErr = Math.max(rowErr, Math.abs(s - sum[y * 4])); }
    return {wrong: bad, worstDiff: worst, rowErr, glError: gl.getError()};
  }, {vs: rd('fullscreen.vert'), enc: c + rd('merge/encode.frag'), row: c + rd('merge/rowsum.frag')})));
  await b.close();
})();
