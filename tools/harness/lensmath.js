// Mirror of app LensMath.kt — keep identical.
function lensUniforms(lens, p, phoneEq, longSide) {
  const native = lens.focal <= 0;
  const fEff = p.equiv ? lens.focal : phoneEq * lens.sensorW / 36;
  const m = p.equiv ? (lens.focal * 36 / lens.sensorW) / phoneEq : 1;
  const A = fEff / p.fNumber;
  const Smm = p.focusD * m * 1000;
  const K = native ? 0 : p.strength * 0.5 * A * fEff / Math.max(Smm - fEff, 1) / lens.sensorW * longSide;
  const maxCoc = 0.045 * longSide;
  return { cocK: K, maxCoc, disp: p.disp * 0.10 * Math.min(Math.abs(K), maxCoc) };
}
