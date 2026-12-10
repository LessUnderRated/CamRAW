// node tools/harness/alignrun.js DIR : GPU alignment (WebGL2, app shaders) vs the CPU aligner on AlignGpuExport data
const { chromium } = require('playwright');
const http = require('http'), fs = require('fs'), path = require('path');
const root = path.resolve(__dirname, '../..'); const dir = path.resolve(process.argv[2]);
const srv = http.createServer((q, r) => { const u = decodeURIComponent(q.url.split('?')[0]);
  const f = u.startsWith('/@abs/') ? u.slice(5) : path.join(root, u);
  fs.readFile(f, (e, d) => { if (e) { r.writeHead(404); r.end(); } else { r.writeHead(200); r.end(d); } }); }).listen(+(process.env.PORT || 8770));
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const pg = await b.newPage(); pg.on('pageerror', e => console.log('ERR', e.message));
  await pg.goto(`http://localhost:${+(process.env.PORT || 8770)}/tools/harness/align.html`);
  console.log('init', await pg.evaluate(() => init()));
  if (process.env.CPUGAIN) await pg.evaluate(() => { window.CPUGAIN = 1; });
  console.log(JSON.stringify(await pg.evaluate(d => run(d).catch(e => ({err: String(e)})), '/@abs' + dir), null, 1));
  await b.close(); srv.close();
})();
