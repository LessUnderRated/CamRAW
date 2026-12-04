// node tools/harness/merge.js : runs merge.html (repo root served) in headless Chromium, writes app/build/mergeharness/new.f32
const { chromium } = require('playwright');
const http = require('http'), fs = require('fs'), path = require('path');
const root = path.resolve(__dirname, '../..');
const srv = http.createServer((q, r) => { const f = path.join(root, decodeURIComponent(q.url.split('?')[0]));
  fs.readFile(f, (e, d) => { if (e) { r.writeHead(404); r.end(); } else { r.writeHead(200); r.end(d); } }); }).listen(8766);
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const pg = await b.newPage(); pg.on('console', m => console.log('page:', m.text())); pg.on('pageerror', e => console.log('ERR', e.message));
  await pg.goto('http://localhost:8766/tools/harness/merge.html');
  try {
    const r = await pg.evaluate(() => run());
    fs.writeFileSync(path.join(root, 'app/build/mergeharness/new.f32'), Buffer.from(r.b64, 'base64'));
    console.log('merged in', (r.ms / 1000).toFixed(1), 's on', r.renderer);
  } catch (e) { console.log('FAILED', e.message || e); }
  await b.close(); srv.close();
})();
