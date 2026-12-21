// node tools/harness/look.js DIR : GpuLook's passes (assets/shaders/look, WebGL2) against PhoneLook.build on LookGpuExport data
const { chromium } = require('playwright');
const fs = require('fs'), path = require('path');
const dir = path.resolve(process.argv[2]), S = path.resolve(__dirname, '../../app/src/main/assets/shaders');
const rd = f => fs.readFileSync(path.join(S, f), 'utf8');
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader'] });
  const pg = await b.newPage(); pg.on('pageerror', e => console.log('ERR', e.message)); await pg.setContent('<canvas></canvas>');
  const common = '#version 300 es\n' + rd('look/common.glsl') + '\n';
  const src = {vs: rd('fullscreen.vert'), fs: Object.fromEntries(['nccrow', 'nccsum', 'diff', 'smooth'].map(n => [n, common + rd('look/' + n + '.frag')]))};
  const b64 = f => fs.readFileSync(path.join(dir, f)).toString('base64');
  for (const name of ['asshot', 'over4']) {
    const J = JSON.parse(fs.readFileSync(path.join(dir, `look_${name}.json`)));
    const r = await pg.evaluate(({src, J, dev, jpg, inv, cpu}) => {
      const F = s => new Float32Array(Uint8Array.from(atob(s), c => c.charCodeAt(0)).buffer);
      const gl = document.querySelector('canvas').getContext('webgl2'); gl.getExtension('EXT_color_buffer_float'); const P = {};
      for (const [n, s] of Object.entries(src.fs)) { const p = gl.createProgram();
        for (const [t, q] of [[gl.VERTEX_SHADER, src.vs], [gl.FRAGMENT_SHADER, s]]) { const h = gl.createShader(t); gl.shaderSource(h, q); gl.compileShader(h); gl.attachShader(p, h); }
        gl.linkProgram(p); if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw n + gl.getProgramInfoLog(p); P[n] = p; }
      const tex = (w, h, d, rgb) => { const t = gl.createTexture(); gl.bindTexture(gl.TEXTURE_2D, t); gl.texImage2D(gl.TEXTURE_2D, 0, rgb ? gl.RGB32F : gl.RGBA32F, w, h, 0, rgb ? gl.RGB : gl.RGBA, gl.FLOAT, d || null);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.NEAREST); gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.NEAREST); return {t, w, h}; };
      const fb = gl.createFramebuffer();
      const attach = o => { gl.bindFramebuffer(gl.FRAMEBUFFER, fb); for (let i = 0; i < 4; i++) gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0 + i, gl.TEXTURE_2D, o[i] ? o[i].t : null, 0); gl.drawBuffers(o.map((_, i) => gl.COLOR_ATTACHMENT0 + i)); };
      const draw = (n, o, w, tx, u) => { const p = P[n]; attach(o); gl.viewport(0, 0, w, o[0].h); gl.useProgram(p); const L = x => gl.getUniformLocation(p, x);
        gl.uniform2i(L('uG'), J.gw, J.gh); gl.uniform2i(L('uB'), J.bw, J.bh); tx.forEach(([k, T], i) => { gl.activeTexture(gl.TEXTURE0 + i); gl.bindTexture(gl.TEXTURE_2D, T.t); gl.uniform1i(L(k), i); });
        if (u) u(L); gl.drawArrays(gl.TRIANGLES, 0, 3); const e = gl.getError(); if (e) throw n + ' ' + e; };
      const read = (T, w) => { attach([T]); const a = new Float32Array(w * T.h * 4); gl.readPixels(0, 0, w, T.h, gl.RGBA, gl.FLOAT, a); return a; };
      const lum = (a, n) => { const o = new Float32Array(n * 4); for (let i = 0; i < n; i++) { for (let c = 0; c < 3; c++) o[i * 4 + c] = a[i * 3 + c]; o[i * 4 + 3] = 0.2126 * a[i * 3] + 0.7152 * a[i * 3 + 1] + 0.0722 * a[i * 3 + 2]; } return o; };
      const D = tex(J.gw, J.gh, lum(F(dev), J.gw * J.gh)), Jt = tex(J.bw, J.bh, lum(F(jpg), J.bw * J.bh)), I = tex(1024, 32, F(inv), true);
      const K = 81, R = [tex(K, J.gh), tex(K, J.gh)], Q = [tex(K, 1), tex(K, 1)];
      const corr = (n, sa, sb, sab, saa, sbb) => { if (n < 100) return -1; const c = sab / n - sa / n * (sb / n), va = saa / n - (sa / n) ** 2, vb = sbb / n - (sb / n) ** 2; return va <= 1e-9 || vb <= 1e-9 ? -1 : c / Math.sqrt(va * vb); };
      const score = f => { const k = f.length / 4; draw('nccrow', R, k, [['uDev', D], ['uJpg', Jt]], L => gl.uniform4fv(L('uP'), f)); draw('nccsum', Q, k, [['uS0', R[0]], ['uS1', R[1]]]);
        const a = read(Q[0], k), c = read(Q[1], k); return Array.from({length: k}, (_, i) => corr(a[i * 4], a[i * 4 + 1], a[i * 4 + 2], a[i * 4 + 3], c[i * 4], c[i * 4 + 1])); };
      let p = [1, 0, 0, 0], best = -2, rounds = 0; const st = [0.02, 0.02, 0.01, 0.01]; const t0 = performance.now();      // GpuLook.register
      while (st[0] >= 0.0002 && rounds++ < 40) { const f = new Float32Array(K * 4);
        for (let k = 0; k < K; k++) { let q = k; for (let i = 0; i < 4; i++) { f[k * 4 + i] = p[i] + (q % 3 - 1) * st[i]; q = (q / 3) | 0; } }
        const v = score(f); let top = 40; for (let k = 0; k < K; k++) if (v[k] > v[top] + 1e-6) top = k; best = Math.max(v[40], v[top]);
        if (top === 40) for (let i = 0; i < 4; i++) st[i] *= 0.5; else p = Array.from(f.slice(top * 4, top * 4 + 4)); }
      const ms = performance.now() - t0, raw = tex(J.gw, J.gh), out = tex(J.gw, J.gh);
      draw('diff', [raw], J.gw, [['uDev', D], ['uJpg', Jt], ['uInv', I]], L => gl.uniform4f(L('uP1'), ...p)); draw('smooth', [out], J.gw, [['uDev', D], ['uDiff', raw]]);
      const a = read(out, J.gw), c = F(cpu); let sum = 0, mx = 0, big = 0; const n = J.gw * J.gh;
      for (let i = 0; i < n; i++) for (let k = 0; k < 3; k++) { const d = Math.abs(a[i * 4 + k] - c[i * 3 + k]); sum += d; mx = Math.max(mx, d); if (d > 4 / 255) big++; }
      return {p: p.map(v => +v.toFixed(5)), best, rounds, ms: Math.round(ms), mean: sum / n / 3, max: mx, over4: big / n / 3};
    }, {src, J, dev: b64(`look_dev_${name}.f32`), jpg: b64(`look_jpg_${name}.f32`), inv: b64('look_inv.f32'), cpu: b64(`look_diff_${name}.f32`)});
    console.log(name, 'GPU', JSON.stringify(r)); console.log(name, 'CPU', J.info);
  }
  await b.close();
})();
