const { chromium } = require('playwright');
const http = require('http'), fs = require('fs'), path = require('path');
const root = __dirname, out = path.join(root, 'out'); fs.mkdirSync(out, { recursive: true });
const types = { '.js': 'text/javascript', '.html': 'text/html; charset=utf-8' };
const srv = http.createServer((q, r) => { const f = path.join(root, decodeURIComponent(q.url.split('?')[0]));
  fs.readFile(f, (e, d) => { if (e) { r.writeHead(404); r.end(); } else { r.writeHead(200, { 'Content-Type': types[path.extname(f)] || 'application/octet-stream' }); r.end(d); } }); }).listen(8766);
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const pg = await b.newPage(); pg.on('pageerror', e => console.log('ERR', e.message)); pg.on('console', m => { if (m.type() === 'error') console.log('console', m.text()); });
  await pg.goto('http://localhost:8766/lensgen.html'); await pg.waitForFunction(() => window.READY, null, { timeout: 60000 });
  const ids = process.argv[2] ? process.argv[2].split(',') : await pg.evaluate(() => window.LENS_IDS);
  for (const id of ids) {
    const t = Date.now(); const url = await pg.evaluate(i => window.renderLens(i), id);
    fs.writeFileSync(path.join(out, id + '.png'), Buffer.from(url.split(',')[1], 'base64'));
    console.log(id, ((Date.now() - t) / 1000).toFixed(1) + 's');
  }
  await b.close(); srv.close();
})();
