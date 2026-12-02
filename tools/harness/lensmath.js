// Mirror of app LensMath.kt — keep identical.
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
  const fieldPx = native ? 0 : (p.field || 0) * (0.25 + 0.75 * open) * 0.006 * longSide;
  const diffPx = native ? 0 : 1.22 * 0.00055 * p.fNumber / lens.sensorW * longSide;
  const n = Math.round(p.blades); const starN = n < 3 ? 0 : (n % 2 === 0 ? n : 2 * n); const closed = 1 - open;
  return { cocK: K, maxCoc, disp: p.disp * 0.10 * Math.min(Math.abs(K), maxCoc),
           round: p.round + (1 - p.round) * open, cat: p.cat * open, vignette: p.vignette * (0.3 + 0.7 * open),
           fieldPx, diffPx, starAmt: (p.stars || 0) * (0.12 + 0.88 * closed * closed), starN, starLen: 0.03 + 0.07 * closed,
           distortK: (p.distort || 0) / 100 * 2 };
}
