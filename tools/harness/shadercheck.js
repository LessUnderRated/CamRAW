// node tools/harness/shadercheck.js : compiles every app shader (with its directory's common.glsl) in WebGL2
const { chromium } = require('playwright');
const fs = require('fs'), path = require('path');
const S = path.resolve(__dirname, '../../app/src/main/assets/shaders');
(async () => {
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader'] });
  const pg = await b.newPage(); await pg.setContent('<canvas></canvas>');
  const vs = fs.readFileSync(path.join(S, 'fullscreen.vert'), 'utf8');
  const jobs = [];
  jobs.push({name: 'area (bokeh.frag)', src: fs.readFileSync(path.join(S, 'bokeh.frag'), 'utf8').replace('\n', '\n#define AREA_MAP\n')});
  for (const d of ['', 'merge', 'align', 'develop', 'look']) {
    const dir = path.join(S, d); const common = d && fs.existsSync(path.join(dir, 'common.glsl')) ? fs.readFileSync(path.join(dir, 'common.glsl'), 'utf8') : '';
    for (const f of fs.readdirSync(dir).filter(f => f.endsWith('.frag'))) {
      let src = fs.readFileSync(path.join(dir, f), 'utf8');
      if (!src.startsWith('#version')) src = '#version 300 es\n' + common + '\n' + src;
      jobs.push({name: (d ? d + '/' : '') + f, src});
    }
  }
  const res = await pg.evaluate(({vs, jobs}) => {
    const gl = document.querySelector('canvas').getContext('webgl2'); const out = [];
    for (const j of jobs) {
      const p = gl.createProgram(); let err = '';
      for (const [t, s] of [[gl.VERTEX_SHADER, vs], [gl.FRAGMENT_SHADER, j.src]]) { const sh = gl.createShader(t); gl.shaderSource(sh, s); gl.compileShader(sh); if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS)) err += gl.getShaderInfoLog(sh); gl.attachShader(p, sh); }
      if (!err) { gl.linkProgram(p); if (!gl.getProgramParameter(p, gl.LINK_STATUS)) err = 'link: ' + gl.getProgramInfoLog(p); }
      out.push([j.name, err]);
    }
    return out;
  }, {vs, jobs});
  let bad = 0; for (const [n, e] of res) if (e) { bad++; console.log('FAIL', n, e.split('\n').slice(0, 3).join(' | ')); }
  console.log(`${res.length - bad}/${res.length} shaders compile`);
  await b.close(); process.exit(bad ? 1 : 0);
})();
