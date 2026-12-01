// node run.js <harnessRoot> <outDir> : renders lens scenarios with the app's shaders in headless Chromium (SwiftShader).
const { chromium } = require('playwright');
const http = require('http'), fs = require('fs'), path = require('path');
const [root, outDir] = process.argv.slice(2);
const srv = http.createServer((q, r) => { const f = path.join(root, decodeURIComponent(q.url.split('?')[0]));
  fs.readFile(f, (e, d) => { if (e) { r.writeHead(404); r.end(); } else { r.writeHead(200); r.end(d); } }); }).listen(8765);
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const pg = await b.newPage(); pg.on('console', m => console.log('page:', m.text())); pg.on('pageerror', e => console.log('ERR', e.message));
  await pg.goto('http://localhost:8765/harness.html'); console.log(await pg.evaluate(() => init()));
  const scen = JSON.parse(fs.readFileSync(path.join(root, 'scenarios.json')));
  for (const s of scen) {
    const r = await pg.evaluate(a => render(a.photo, a.W, a.lens, a.p, a.focus), s);
    fs.writeFileSync(path.join(outDir, s.name + '.png'), Buffer.from(r.url.split(',')[1], 'base64'));
    console.log(s.name, 'focus', r.focusD.toFixed(2), 'm cocK', r.cocK.toFixed(1), 'px', (r.ms / 1000).toFixed(1) + 's', 'glErr', r.err);
  }
  await b.close(); srv.close();
})();
