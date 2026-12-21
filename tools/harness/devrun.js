// node tools/harness/devrun.js DIR [case,...] : GPU develop (WebGL2, app shaders) vs the CPU develop on DevelopGpuExport data
const { chromium } = require('playwright');
const http = require('http'), fs = require('fs'), path = require('path');
const root = path.resolve(__dirname, '../..'); const dir = path.resolve(process.argv[2]);
const cases = (process.argv[3] || 'asshot,over4,merged').split(',');
const srv = http.createServer((q, r) => { const u = decodeURIComponent(q.url.split('?')[0]);
  const f = u.startsWith('/@abs/') ? u.slice(5) : path.join(root, u);
  fs.readFile(f, (e, d) => { if (e) { r.writeHead(404); r.end(); } else { r.writeHead(200); r.end(d); } }); }).listen(+(process.env.PORT || 8769));
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const pg = await b.newPage(); pg.on('pageerror', e => console.log('ERR', e.message)); pg.on('console', m => console.log('page:', m.text()));
  await pg.goto(`http://localhost:${+(process.env.PORT || 8769)}/tools/harness/develop.html`);
  console.log('init', await pg.evaluate(() => init()));
  await pg.evaluate(a => { window.ORIENT = a.o; window.CROP = a.c; window.F32 = a.f; }, {f: +(process.env.F32 || 0), o: +(process.env.ORIENT || 0), c: +(process.env.CROP || 1)});
  for (const c of cases) {
    const r = await pg.evaluate(a => run(a.d, a.c).catch(e => ({err: String(e)})), {d: '/@abs' + dir, c});
    if (r.err) { console.log(c, 'ERROR', r.err); continue; }
    fs.writeFileSync(path.join(dir, `diff_${c}.png`), Buffer.from(r.diff.split(',')[1], 'base64'));
    fs.writeFileSync(path.join(dir, `gpu_${c}.png`), Buffer.from(r.gpu.split(',')[1], 'base64'));
    console.log(`${c}: mean |d| ${r.mean.toFixed(4)} · max ${r.max} at ${JSON.stringify(r.worst)} · >1: ${(r.gt1 * 100).toFixed(3)}% >2: ${(r.gt2 * 100).toFixed(3)}% >8: ${(r.gt8 * 100).toFixed(4)}% · hist ${r.hist} · ltm k ${r.ltmK} · ${r.ms} ms (swiftshader)`);
  }
  await b.close(); srv.close();
})();
