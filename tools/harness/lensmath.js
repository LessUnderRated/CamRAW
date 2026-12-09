// Mirror of app LensMath.kt (uniforms) and FlareSources.kt (find / uniforms / ghosts) — keep identical.
// mapping: 0 = EQUIV (phone framing, real lens at same-magnification distance), 1 = REAL, 2 = FOV (cropped)
function lensUniforms(lens, p, phoneEq, longSide) {
  const native = lens.focal <= 0;
  const mapping = p.mapping ?? (p.equiv === false ? 1 : 0);
  const eq = lens.focal * 36 / lens.sensorW;
  const fEff = mapping === 1 ? phoneEq * lens.sensorW / 36 : lens.focal;
  const m = mapping === 0 ? eq / phoneEq : 1;
  const A = fEff / p.fNumber;
  const Smm = Math.max(p.focusD * m, lens.minFocus || 0) * 1000;
  const K = native ? 0 : p.strength * 0.5 * A * fEff / Math.max(Smm - fEff, 1) / lens.sensorW * longSide;
  const maxCoc = 0.12 * longSide;
  const open = lens.maxF <= 0 ? 1 : Math.min(1, Math.max(0, 1 - Math.log2(p.fNumber / lens.maxF) / 1.5));
  const stops = lens.maxF <= 0 ? 0 : 2 * Math.log2(Math.max(1, p.fNumber / lens.maxF));
  const fade = Math.pow(2, -Math.pow(stops, 1.5)), shut = 1 - fade;
  // LensMath: rounded blades turn polygonal ~2 stops down (keeps a quarter of the rounding)
  const roundSD = p.round * Math.min(1, Math.max(0.25, 1 - (stops - 2) / 3));
  const round = roundSD + (1 - roundSD) * 0.7 * fade;
  const fieldPx = native ? 0 : (p.field || 0) * (0.25 + 0.75 * open) * 0.0012 * longSide;
  const diffPx = native ? 0 : 0.87 * 0.00055 * p.fNumber / lens.sensorW * longSide;
  const vigEv = native ? 0 : (p.vignette || 0) * 4 * fade;
  const hd = 0.601 * lens.sensorW, vigNat = (native || !(p.vignette > 0)) ? 0 : Math.pow(hd / Math.max(lens.focal, 1), 2) * Math.min(1, p.vignette * 10);
  const n = Math.round(p.blades); const starN = n < 3 ? 0 : (n % 2 === 0 ? n : 2 * n);
  const starAmt = (p.stars || 0) * shut * Math.sqrt(shut) * (0.4 + 0.6 * (1 - Math.min(1, Math.max(0, roundSD))));
  const nRatio = lens.maxF <= 0 ? 1 : Math.max(1, p.fNumber / lens.maxF);
  return { cocK: K, maxCoc, disp: native ? 0 : (p.disp || 0) * 0.0007 * longSide / nRatio, round, cat: p.cat || 0, vignette: vigEv, vigNat,
           fieldPx, diffPx, starAmt, starN, starLen: 0.0023 * Math.sqrt(p.fNumber), distortK: (p.distort || 0) / 100,
           bloom: native ? 0 : (p.bloom || 0) * (0.15 + 0.85 * fade), fade, catN: nRatio,
           astigPx: native ? 0 : (p.astig || 0) * 0.0015 * longSide / nRatio, apodA: (p.apod || 0) * 3.9 / (nRatio * nRatio),
           diffRim: 0.3 * shut, saC0: 0.015 * longSide * (1 + 8 * Math.max(0, Math.abs(p.rim || 0) - 0.5) ** 2) , stepM: m, minFocus: native ? 0 : (lens.minFocus || 0) };   // LensMath: grows with the SA
}
// FlareSources.find: connected regions of the bright pass alpha (row 0 = image top)
function findSources(rgba, w, h, max = 6) {
  const n = w * h, lab = new Int32Array(n), stack = new Int32Array(n), out = []; const T = 0.35;
  for (let s0 = 0; s0 < n; s0++) {
    if (lab[s0] || rgba[s0 * 4 + 3] < T) continue;
    let sp = 0; stack[sp++] = s0; lab[s0] = 1;
    let sw = 0, sx = 0, sy = 0, sr = 0, sg = 0, sb = 0, cnt = 0, peak = 0;
    while (sp > 0) {
      const i = stack[--sp], x = i % w, y = (i / w) | 0, a = rgba[i * 4 + 3];
      sw += a; sx += a * (x + 0.5); sy += a * (y + 0.5); cnt++; peak = Math.max(peak, a);
      sr += rgba[i * 4] * a; sg += rgba[i * 4 + 1] * a; sb += rgba[i * 4 + 2] * a;
      for (const j of [x > 0 ? i - 1 : -1, x < w - 1 ? i + 1 : -1, y > 0 ? i - w : -1, y < h - 1 ? i + w : -1])
        if (j >= 0 && !lab[j] && rgba[j * 4 + 3] >= T) { lab[j] = 1; stack[sp++] = j; }
    }
    const m = Math.max(1e-6, sr, sg, sb), cl = v => Math.min(1, Math.max(0.05, v / m));
    out.push({x: sx / sw / w, y: sy / sw / h, radius: Math.sqrt(sw / Math.PI) / Math.max(w, h), area: sw / n, r: cl(sr), g: cl(sg), b: cl(sb), peak});
  }
  return out.sort((a, b) => b.area - a.area).slice(0, max);
}
function sourceUniforms(src, maxN = 6) {
  const a = new Float32Array(maxN * 4), c = new Float32Array(maxN * 3);
  src.slice(0, maxN).forEach((s, i) => {
    a[i * 4] = s.x; a[i * 4 + 1] = s.y; a[i * 4 + 2] = Math.max(s.radius, 0.002);
    a[i * 4 + 3] = Math.min(40, Math.pow(s.radius / 0.01, 2));
    c[i * 3] = s.r; c[i * 3 + 1] = s.g; c[i * 3 + 2] = s.b;
  });
  return {n: Math.min(src.length, maxN), a, c};
}
function javaHash(s) { let h = 0; for (let i = 0; i < s.length; i++) h = (Math.imul(31, h) + s.charCodeAt(i)) | 0; return h; }
const smoothstepJ = (a, b, x) => { const t = Math.min(1, Math.max(0, (x - a) / (b - a))); return t * t * (3 - 2 * t); };
function ghostTable(lensId, count, halo, coat, fNumber, maxN = 10, haloColor = null) {
  const M64 = (1n << 64n) - 1n;
  let seed = (BigInt.asUintN(64, BigInt(javaHash(lensId))) ^ 0x5DEECE66Dn) & M64;
  const rnd = () => { seed = (seed * 6364136223846793005n + 1442695040888963407n) & M64; const v = Number((seed >> 33n) & 0xFFFFFFn); return v / 0xFFFFFF; };
  const g = new Float32Array(maxN * 4), c = new Float32Array(maxN * 3);
  const multi = [[0.55, 1, 0.6], [1, 0.55, 0.95], [1, 0.78, 0.42], [0.55, 0.75, 1]];
  const single = [[0.9, 0.5, 1], [1, 0.6, 0.9], [0.75, 0.55, 1], [1, 0.75, 0.6]];
  const stop = Math.min(3, Math.max(0.08, 2.8 / Math.max(fNumber, 0.7)));
  let k = 0; const n = Math.min(8, Math.max(0, Math.round(count)));
  for (let i = 0; i < n; i++) {
    const m = i === 0 ? -1 + 0.06 * (rnd() - 0.5) : -1.7 + 2.9 * rnd();
    const base = i === 0 ? 0.012 + 0.01 * rnd() : 0.03 * Math.pow(20, rnd());
    const w = i === 0 ? 1.6 : 0.4 + 0.8 * rnd();
    const ci = Math.min(3, Math.max(0, Math.floor(rnd() * 4)));
    g[k * 4] = m; g[k * 4 + 1] = Math.min(1.0, Math.max(0.006, base * stop)); g[k * 4 + 2] = w; g[k * 4 + 3] = 0;
    for (let j = 0; j < 3; j++) c[k * 3 + j] = multi[ci][j] + coat * (single[ci][j] - multi[ci][j]);
    k++;
  }
  if (halo > 0.001 && k < maxN) {
    g[k * 4] = 0.35 + 0.3 * rnd(); g[k * 4 + 1] = Math.min(0.45, Math.max(0.12, 0.28 * Math.min(stop, 1.5))); g[k * 4 + 2] = halo * 2.5 * smoothstepJ(0.2, 0.6, stop); g[k * 4 + 3] = 1;
    const hc = haloColor || [0.85, 0.92, 1];   // Lens.haloColor
    c[k * 3] = hc[0]; c[k * 3 + 1] = hc[1]; c[k * 3 + 2] = hc[2]; k++;
  }
  return {n: k, g, c};
}
