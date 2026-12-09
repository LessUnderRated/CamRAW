// node tools/harness/grain.js [W] [sd] : GRAIN check - flat grey with known noise, depth from in focus (left) to far (right);
// prints the measured grain (sd of 8-bit luma) per column band with the band's CoC. Ideal: the same sd everywhere.
const { chromium } = require('playwright');
const http = require('http'), fs = require('fs'), path = require('path');
const root = path.resolve(__dirname, '../..'); const W = +(process.argv[2] || 720); const SD = +(process.argv[3] || 8);
const srv = http.createServer((q, r) => { const f = path.join(root, decodeURIComponent(q.url.split('?')[0]));
  fs.readFile(f, (e, d) => { if (e) { r.writeHead(404); r.end(); } else { r.writeHead(200); r.end(d); } }); }).listen(+(process.env.PORT || 8768));
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const pg = await b.newPage(); pg.on('pageerror', e => console.log('ERR', e.message));
  await pg.goto(`http://localhost:${+(process.env.PORT || 8768)}/tools/harness/effects.html`);
  await pg.evaluate(() => init());
  const res = await pg.evaluate(async a => {
    window.NOISE = {sd: a.sd, area: a.sigma > 0.05 ? Math.max(1, 4 * Math.PI * a.sigma * a.sigma) : 1, slope: a.slope, sigma: a.sigma};
    const C = setup('noise', a.W, a.lens, {fNumber: a.f});
    const r = await pipeline('', C, C.S.cv, null, [C.W, C.H], true, +a.taps);
    const bands = 36, bw = Math.floor(r.w / bands), out = [];
    for (let k = 0; k < bands; k++) {
      let s = 0, s2 = 0, n = 0;
      for (let y = 8; y < r.h - 8; y++) for (let x = k * bw + 1; x < (k + 1) * bw - 1; x++) {
        const i = (y * r.w + x) * 4; const v = 0.2126 * r.px[i] + 0.7152 * r.px[i + 1] + 0.0722 * r.px[i + 2]; s += v; s2 += v * v; n++;
      }
      const m = s / n; out.push({coc: Math.abs(COC[Math.floor((k + 0.5) * bw)]), mean: m, sd: Math.sqrt(s2 / n - m * m)});
    }
    return {out, url: toUrl(r)};
  }, {W, sd: SD, taps: process.env.TAPS || 160, slope: +(process.env.SLOPE || 0.55), lens: process.env.LENS || 'planar50', f: +(process.env.FN || 1.4), sigma: +(process.env.SIGMA || 0)});
  if (process.env.OUT) fs.writeFileSync(process.env.OUT, Buffer.from(res.url.split(',')[1], 'base64'));
  console.log('band  coc(px)  mean   grain sd  (photo sd ' + SD + ')');
  res.out.forEach((o, k) => console.log(String(k).padStart(4), o.coc.toFixed(2).padStart(7), o.mean.toFixed(1).padStart(7), o.sd.toFixed(2).padStart(8), '#'.repeat(Math.round(o.sd * 4))));
  await b.close(); srv.close();
})();
