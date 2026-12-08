// node tools/harness/effects.js OUTDIR [W] : renders every effect at 0 / mid / max on its scene (see effects.html)
const { chromium } = require('playwright');
const http = require('http'), fs = require('fs'), path = require('path');
const root = path.resolve(__dirname, '../..'); const out = process.argv[2]; const W = +(process.argv[3] || 720);
const srv = http.createServer((q, r) => { const u = decodeURIComponent(q.url.split('?')[0]);
  const f = u.startsWith('/@abs/') ? u.slice(5) : path.join(root, u);     // /@abs/<absolute path>: files outside the repo
  fs.readFile(f, (e, d) => { if (e) { r.writeHead(404); r.end(); } else { r.writeHead(200); r.end(d); } }); }).listen(+(process.env.PORT || 8767));
// [name, scene, lens, param, values, extra base params]
const T = [
  ['aperture', 'lights', 'planar50', 'fNumber', [1.4, 2.8, 8]],
  ['strength', 'lights', 'planar50', 'strength', [0, 1, 2]],
  ['dispersion', 'lights', 'planar50', 'disp', [0, 0.5, 1]],
  ['lateral', 'grid', 'planar50', 'lateral', [-1, 0, 1]],
  ['swirl', 'lights', 'planar50', 'swirl', [0, 0.5, 1]],
  ['catseye', 'lights', 'planar50', 'cat', [0, 0.5, 1]],
  ['blades', 'lights', 'planar50', 'blades', [0, 6, 9], {round: 0, fNumber: 4}],
  ['roundness', 'lights', 'planar50', 'round', [0, 0.5, 1], {blades: 6, fNumber: 4}],
  ['rotation', 'lights', 'planar50', 'rot', [0, 15, 30], {blades: 6, round: 0, fNumber: 4}],
  ['rim', 'lights', 'planar50', 'rim', [-1, 0, 1]],
  ['onion', 'lights', 'planar50', 'onion', [0, 0.5, 1]],
  ['apodize', 'lights', 'planar50', 'apod', [0, 0.5, 1]],
  ['squeeze', 'lights', 'planar50', 'squeeze', [1, 1.5, 2]],
  ['astigmatism', 'lights', 'planar50', 'astig', [0, 0.5, 1]],
  ['ghosts', 'sun', 'planar50', 'flare', [0, 0.5, 1], {ghosts: 5}],
  ['count', 'sun', 'planar50', 'ghosts', [0, 4, 8], {flare: 1}],
  ['halo', 'sun', 'planar50', 'halo', [0, 0.5, 1]],
  ['halo+ghosts', 'sun', 'planar50', 'halo', [0, 0.5, 1], {flare: 0.6, ghosts: 3}],
  ['halo-lights', 'lights', 'xf23', 'halo', [0, 0.45, 1], {flare: 0.7, ghosts: 6, fNumber: 1.4}],
  ['halo-night', 'night', 'helios44', 'halo', [0, 0.7, 1], {fNumber: 2}],
  ['coating', 'sun', 'planar50', 'coat', [0, 0.5, 1], {flare: 1, ghosts: 5, halo: 1}],
  ['sunstar', 'sun', 'planar50', 'stars', [0, 0.5, 1], {blades: 6, round: 0, fNumber: 11}],
  ['streak', 'sun', 'planar50', 'streak', [0, 0.5, 1]],
  ['haze', 'sun', 'planar50', 'haze', [0, 0.5, 1]],
  ['distortion', 'grid', 'planar50', 'distort', [-3, 0, 3]],
  ['field', 'grid', 'planar50', 'field', [0, 0.5, 1]],
  ['warmth', 'chart', 'planar50', 'warm', [-1, 0, 1]],
  ['exposure', 'chart', 'planar50', 'exposure', [-1, 0, 1]],
  ['highlights', 'lights', 'planar50', 'highlights', [0, 0.5, 1]],
  ['bloom', 'sun', 'planar50', 'bloom', [0, 0.5, 1]],
  ['bloom-lights', 'lights', 'planar50', 'bloom', [0, 0.5, 1]],
  ['vignette', 'grid', 'planar50', 'vignette', [0, 0.5, 1]],
  ['grain', 'chart', 'planar50', 'grain', [1, 1.5, 2]],
  ['chrome', 'chart', 'planar50', 'chrome', [0, 0.5, 1]],
  ['chromeblue', 'chart', 'planar50', 'chromeBlue', [0, 0.5, 1]],
  ['range', 'lights', 'planar50', 'range', [0, 0.5, 1]],
  ['strength2', 'lights', 'planar50', 'strength', [0, 1, 2]],
  ['exposure2', 'chart', 'planar50', 'exposure', [-1, 0, 1]],
  ['range2', 'lights', 'planar50', 'range', [0, 0.5, 1], {highlights: 1}],
  ['d-swirl', 'disc', 'planar50', 'swirl', [0, 0.5, 1], {highlights: 1}],
  ['d-disp', 'lights', 'planar50', 'disp', [0, 0.5, 1], {highlights: 1}],
  ['d-squeeze', 'disc', 'planar50', 'squeeze', [1, 1.5, 2], {highlights: 1, cat: 1}],
  ['d-round', 'disc', 'planar50', 'round', [0, 0.5, 1], {highlights: 1, blades: 7, fNumber: 2.8}],
  ['d-roundopen', 'disc', 'planar50', 'fNumber', [1.4, 2.0, 2.8], {highlights: 1, blades: 7, round: 0}],
  ['d-onion', 'disc', 'planar50', 'onion', [0, 0.5, 1], {highlights: 1}],
  ['d-blades', 'disc', 'planar50', 'blades', [5, 6, 9], {highlights: 1, round: 0, fNumber: 4}],
  ['d-bladesf', 'discf', 'planar50', 'blades', [5, 6, 9], {highlights: 1, round: 0, fNumber: 4}],
  // single discs, LensTip style (wide open / 1 stop / 2 stops down), behind and in front of focus
  ['d-sony50', 'disc', 'planar50', 'fNumber', [1.4, 2.0, 2.8], {blades: 7, round: 0.3, cat: 1, highlights: 1, rim: 0.3, onion: 0}],
  ['d-sigma50', 'disc', 'planar50', 'fNumber', [1.4, 2.0, 2.8], {blades: 11, round: 0.8, cat: 1, highlights: 1, rim: 0.2, onion: 1}],
  ['d-nokton', 'disc', 'planar50', 'rim', [0, 0.5, 1], {highlights: 1}],
  ['d-front', 'discf', 'planar50', 'rim', [0, 0.5, 1], {highlights: 1, blades: 7, round: 0.3, fNumber: 2.0}],
  ['d-apod', 'disc', 'planar50', 'apod', [0, 0.5, 1], {highlights: 1}],
  ['d-astig', 'disc', 'planar50', 'astig', [0, 0.5, 1], {highlights: 1}],
  ['d-astigf', 'discf', 'planar50', 'astig', [0, 0.5, 1], {highlights: 1}],
  // reference-matched: Canon 24-70 II at 70 mm f/2.8 (multicoat ghosts), Sony FE 50/1.8 at f/11 (7 blades: 14 spikes)
  ['ref-ghost', 'sun', 'planar50', 'fNumber', [2.8, 5.6, 11], {flare: 1, ghosts: 6, halo: 0.5, coat: 0, blades: 9, round: 0.6}],
  ['ref-star', 'sun', 'planar50', 'fNumber', [2.8, 5.6, 11], {stars: 1, blades: 7, round: 0, flare: 0.5, ghosts: 4}],
  // zoomed shape checks: f/4, lights boosted so the discs read clearly
  ['zblades', 'lights', 'planar50', 'blades', [0, 6, 9], {round: 0, fNumber: 4, highlights: 1}],
  ['zround', 'lights', 'planar50', 'round', [0, 0.5, 1], {blades: 6, fNumber: 4, highlights: 1}],
  ['zrot', 'lights', 'planar50', 'rot', [0, 15, 30], {blades: 6, round: 0, fNumber: 4, highlights: 1}],
  ['zrim', 'lights', 'planar50', 'rim', [-1, 0, 1], {highlights: 1}],
  ['zonion', 'lights', 'planar50', 'onion', [0, 0.5, 1], {highlights: 1}],
  ['zapod', 'lights', 'planar50', 'apod', [0, 0.5, 1], {highlights: 1}],
  ['zsqueeze', 'lights', 'planar50', 'squeeze', [1, 1.5, 2], {highlights: 1}],
  ['zcat', 'lights', 'planar50', 'cat', [0, 0.5, 1], {highlights: 1}],
  ['zswirl', 'lights', 'planar50', 'swirl', [0, 0.5, 1], {highlights: 1}],
  ['zastig', 'lights', 'planar50', 'astig', [0, 0.5, 1], {highlights: 1}],
  ['zdisp', 'lights', 'planar50', 'disp', [0, 0.5, 1], {highlights: 1}],
  ['xf23-strong', 'street', 'xf23', 'flare', [4, 8, 16], {fNumber: 1.4, ghosts: 6, halo: 0.45, coat: 0.1, stars: 0, haze: 0, highlights: 0.36, bloom: 0, blades: 9, round: 0.85}],
  ['xf23-street', 'street', 'xf23', 'flare', [0, 0.7, 1.4], {fNumber: 1.4, ghosts: 6, halo: 0.45, coat: 0.1, stars: 0.6, haze: 0.15, highlights: 0.36, bloom: 0.1, blades: 9, round: 0.85}],
  // FILTER ghosts at night (focused far: sharp) and up close (f/1.4 at 1.5 m: soft); HOOD on the real photo and the sun
  ['filter', 'night', 'planar50', 'filter', [0, 1, 3], {fNumber: 5.6, highlights: 0.36}],
  ['filter2', 'night', 'planar50', 'filter', [1, 2, 3], {fNumber: 5.6, highlights: 0.36}],
  ['filter-hl', 'night', 'planar50', 'highlights', [0, 0.36, 1], {fNumber: 5.6, filter: 2}],
  ['filter-wide', 'lights', 'planar50', 'filter', [0, 2, 3], {fNumber: 1.4}],
  ['hood', 'sun', 'planar50', 'hood', [1, 0, 0], {haze: 1}],
  ['p-hood', 'photo', 'rf85', 'hood', [1, 0, 0], {haze: 1, fNumber: 1.2}],
  // depth controls on a real photo + its Depth Pro 2 map (PHOTO_DIR: photo.jpg, depth.bin, meta.json), focus on the fountain
  ['p-edges', 'photo', 'rf85', 'edges', [0.25, 1, 3], {fNumber: 1.2}],
  ['p-smooth', 'photo', 'rf85', 'smooth', [0.5, 1, 2], {fNumber: 1.2}],
  ['p-farclip', 'photo', 'rf85', 'farClip', [20, 60, 1000], {fNumber: 1.2}],
  ['p-focalcal', 'photo', 'rf85', 'depthScale', [0.7, 1, 1.3], {fNumber: 1.2}],
  ['p-mapping', 'photo', 'rf85', 'mapping', [0, 1, 2], {fNumber: 1.2}],
];
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const pg = await b.newPage(); pg.on('pageerror', e => console.log('ERR', e.message));
  await pg.goto(`http://localhost:${+(process.env.PORT || 8767)}/tools/harness/effects.html`);
  console.log('shaders', await pg.evaluate(() => init()));
  if (process.env.PHOTO_DIR) console.log(await pg.evaluate(d => loadPhoto(d), '/@abs' + path.resolve(process.env.PHOTO_DIR)));
  // SPEC=file.json: render [{name, scene, lens, over: {param: value}}] instead of the test table (preset tuning)
  if (process.env.SPEC) {
    for (const j of JSON.parse(fs.readFileSync(process.env.SPEC, 'utf8'))) {
      // the preset's own values under the overrides, as the app applies it ("preset": false for neutral)
      const r = await pg.evaluate(a => render(a.sc, a.W, a.lens, a.over, a.taps), {sc: j.scene, W, lens: j.lens, over: Object.assign({preset: true}, j.over || {}), taps: +(process.env.TAPS || 160)});
      fs.writeFileSync(path.join(out, `${j.name}.png`), Buffer.from(r.url.split(',')[1], 'base64'));
      console.log('rendered', j.name, r.err ? 'gl error ' + r.err : '');
    }
    await b.close(); srv.close(); return;
  }
  const only = process.argv[4] ? process.argv[4].split(',') : null;
  for (const [name, sc, lens, key, vals, extra] of T) {
    if (only && !only.includes(name)) continue;
    for (let i = 0; i < vals.length; i++) {
      const over = Object.assign({}, extra || {}, {[key]: vals[i]});
      const r = await pg.evaluate(a => render(a.sc, a.W, a.lens, a.over, a.taps), {sc, W, lens, over, taps: +(process.env.TAPS || 160)});
      fs.writeFileSync(path.join(out, `${name}_${i}.png`), Buffer.from(r.url.split(',')[1], 'base64'));
      if (r.err) console.log(name, i, 'gl error', r.err);
    }
    console.log('rendered', name);
  }
  await b.close(); srv.close();
})();
