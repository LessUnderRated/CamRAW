// node tools/harness/cropcheck.js OUTDIR : crop render vs the same region of a full render (the infograph's zoom)
const { chromium } = require('playwright');
const http = require('http'), fs = require('fs'), path = require('path');
const root = path.resolve(__dirname, '../..'); const out = process.argv[2];
const srv = http.createServer((q, r) => { const f = path.join(root, decodeURIComponent(q.url.split('?')[0]));
  fs.readFile(f, (e, d) => { if (e) { r.writeHead(404); r.end(); } else { r.writeHead(200); r.end(d); } }); }).listen(8768);
const cases = [
  ['corner-cat', 'lights', {cat: 1, swirl: 0.5, vignette: 1, highlights: 1, distort: 2, lateral: 1}, [0.0, 0.0, 0.3, 0.3]],
  ['grid-corner', 'grid', {distort: -3, lateral: 1, field: 1, vignette: 1}, [0.65, 0.6, 0.35, 0.4]],
  ['sun', 'sun', {flare: 1, ghosts: 5, bloom: 1, haze: 0.5, streak: 0.5}, [0.15, 0.1, 0.3, 0.3]],
  ['night-filter', 'night', {filter: 3, highlights: 0.36, fNumber: 5.6, haze: 0.5, hood: 0}, [0.1, 0.7, 0.3, 0.3]],
];
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const pg = await b.newPage(); pg.on('pageerror', e => console.log('ERR', e.message));
  await pg.goto('http://localhost:8768/tools/harness/effects.html'); await pg.evaluate(() => init());
  for (const [name, sc, over, frame] of cases) {
    const r = await pg.evaluate(a => cropCheck(a.sc, 1600, 'planar50', a.over, a.frame, 160), {sc, over, frame});
    fs.writeFileSync(path.join(out, `cc_${name}_full.png`), Buffer.from(r.cut.split(',')[1], 'base64'));
    fs.writeFileSync(path.join(out, `cc_${name}_crop.png`), Buffer.from(r.crop.split(',')[1], 'base64'));
    console.log(name, 'RMSE crop vs full-render region (8-bit):', r.rmse.toFixed(2), r.err ? 'gl err ' + r.err : '');
  }
  await b.close(); srv.close();
})();
