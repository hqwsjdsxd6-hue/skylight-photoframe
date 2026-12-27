// Photo server for the frame app. Syncs a public iCloud shared album (or just serves a folder of photos) and serves:
//   /frame/manifest            list of items + a change stamp
//   /frame/photo/<id>.jpg      the original photo, byte for byte
//   /frame/bg/<id>.jpg         soft blurred side/top bars at the screen size (needs ffmpeg; optional)
//   /frame/video/<id>.mp4      videos (Range supported)
//   /frame/health
// Configuration: environment variables or server/config.json (see config.example.json). Needs Node 18+.
const http = require('http'), fs = require('fs'), path = require('path'), { spawn, execFile, execFileSync } = require('child_process');
const { syncAlbum } = require('./sync');
let cfg = {}; try { cfg = JSON.parse(fs.readFileSync(path.join(__dirname, 'config.json'), 'utf8')); } catch (e) { /* optional */ }
const ALBUM = process.env.ALBUM_URL || cfg.albumUrl || '';
const SRC = path.resolve(process.env.PHOTO_DIR || cfg.photoDir || path.join(__dirname, 'data', 'photos'));  // drop your own .jpg files here if you are not using an album
const OUT = path.join(__dirname, 'cache');
const PORT = Number(process.env.PORT || cfg.port || 8090);
const SYNC_MIN = Number(process.env.SYNC_MINUTES || cfg.syncMinutes || 15);
const SCREEN = String(process.env.SCREEN || cfg.screen || '1280x800').split('x').map(Number);
const which = (n) => { try { return execFileSync('which', [n], { encoding: 'utf8' }).trim(); } catch (e) { return ''; } };
const FFMPEG = process.env.FFMPEG || which('ffmpeg'), FFPROBE = process.env.FFPROBE || which('ffprobe');
const size = () => ({ w: SCREEN[0] | 0 || 1280, h: SCREEN[1] | 0 || 800 });
const even = (n) => Math.max(2, Math.round(n / 2) * 2);
const SAFE = /^[A-Za-z0-9_-]+$/;
let manifest = { stamp: 0, items: [] };
function loadManifest() {
  const p = path.join(SRC, 'manifest.json'); let st; try { st = fs.statSync(p); } catch (e) { st = null; }
  if (!st) { // plain folder of photos, no album: list the .jpg files; the folder's mtime is the change stamp
    fs.mkdirSync(SRC, { recursive: true }); const ds = fs.statSync(SRC); if (ds.mtimeMs === manifest.stamp) return manifest;
    manifest = { stamp: ds.mtimeMs, items: fs.readdirSync(SRC).filter((n) => /^[A-Za-z0-9_-]+\.jpg$/i.test(n)).map((n) => ({ id: n.replace(/\.jpg$/i, ''), video: false, w: 0, h: 0 })) }; return manifest; }
  if (st.mtimeMs === manifest.stamp) return manifest;
  const list = JSON.parse(fs.readFileSync(p, 'utf8'));
  manifest = { stamp: st.mtimeMs, items: list.filter((x) => x.file).map((x) => ({ id: x.file.replace(/\.jpg$/i, ''), video: !!x.video, w: x.width, h: x.height })) };
  return manifest;
}
const dimsCache = new Map();
// EXIF orientation (1..8) of a JPEG, 1 if absent (ffprobe reports the unrotated size).
function exifOrientation(file) {
  try { const fd = fs.openSync(file, 'r'); const b = Buffer.alloc(65536); const n = fs.readSync(fd, b, 0, b.length, 0); fs.closeSync(fd);
    let o = 2; while (o + 4 < n && b[o] === 0xff) { const mk = b[o + 1], len = b.readUInt16BE(o + 2);
      if (mk === 0xe1 && b.toString('latin1', o + 4, o + 8) === 'Exif') { const t = o + 10, le = b.toString('latin1', t, t + 2) === 'II';
        const r16 = (x) => le ? b.readUInt16LE(x) : b.readUInt16BE(x), r32 = (x) => le ? b.readUInt32LE(x) : b.readUInt32BE(x);
        const ifd = t + r32(t + 4), cnt = r16(ifd); for (let i = 0; i < cnt; i++) { const e = ifd + 2 + i * 12; if (r16(e) === 0x0112) return r16(e + 8); } return 1; }
      o += 2 + len; } } catch (e) { }
  return 1;
}
function probe(file) {
  return new Promise((res, rej) => execFile(FFPROBE, ['-v', 'error', '-select_streams', 'v:0', '-show_entries', 'stream=width,height', '-of', 'csv=p=0', file], (e, o) => {
    if (e) return rej(e); const [w, h] = o.trim().split(',').map(Number); res({ w, h });
  }));
}
// Builds the filter graph: whole photo centred (contain), bars filled from each half of the photo, very soft blur (~1/16 scale).
function graph(pw, ph, W, H, pre = '') {
  const f = Math.min(W / pw, H / ph);
  let w = even(pw * f), h = even(ph * f);
  // Matches the dashboard matte "S": half of the photo cover-filled (1.06x overscale) at 1/16 scale, 3x box blur r=4 (~sigma 4.5), smooth upscale.
  const soft = (bw, bh) => { const sw = Math.max(8, Math.round(bw / 16)), sh = Math.max(8, Math.round(bh / 16));
    return `format=rgb24,scale=${Math.ceil(sw * 1.06)}:${Math.ceil(sh * 1.06)}:force_original_aspect_ratio=increase:flags=area,crop=${sw}:${sh},gblur=sigma=4.47,scale=${bw}:${bh}:flags=bilinear,format=yuv420p`; };
  if (W - w >= 8 && H - h < 8) { // side bars
    const wb = even((W - w) / 2); w = W - 2 * wb; h = H;
    return `[0:v]${pre ? pre.slice(0, -1) + ',' : ''}split=3[a][b][c];[a]scale=${w}:${h}:flags=lanczos[m];` +
      `[b]crop=iw/2:ih:0:0,${soft(wb, H)}[l];` +
      `[c]crop=iw/2:ih:iw/2:0,${soft(wb, H)}[r];[l][m][r]hstack=3`;
  }
  if (H - h >= 8 && W - w < 8) { // top/bottom bars
    const hb = even((H - h) / 2); h = H - 2 * hb; w = W;
    return `[0:v]${pre ? pre.slice(0, -1) + ',' : ''}split=3[a][b][c];[a]scale=${w}:${h}:flags=lanczos[m];` +
      `[b]crop=iw:ih/2:0:0,${soft(W, hb)}[t];` +
      `[c]crop=iw:ih/2:0:ih/2,${soft(W, hb)}[d];[t][m][d]vstack=3`;
  }
  return `[0:v]${pre}scale=${W}:${H}:force_original_aspect_ratio=increase,crop=${W}:${H}`; // aspect already matches
}
const queue = []; let running = 0; const MAX = 2; const inflight = new Map();
function render(id, W, H) {
  const out = path.join(OUT, `${W}x${H}`, `${id}.jpg`);
  if (fs.existsSync(out)) return Promise.resolve(out);
  const key = out; if (inflight.has(key)) return inflight.get(key);
  const p = new Promise((resolve, reject) => {
    queue.push(async () => {
      try {
        const src = path.join(SRC, id + '.jpg'); fs.mkdirSync(path.dirname(out), { recursive: true });
        let d = dimsCache.get(id); if (!d) { d = await probe(src); const ori = exifOrientation(src);
          const tp = { 2: 'hflip', 3: 'hflip,vflip', 4: 'vflip', 5: 'transpose=0', 6: 'transpose=1', 7: 'transpose=3', 8: 'transpose=2' }[ori];
          d = { w: ori >= 5 ? d.h : d.w, h: ori >= 5 ? d.w : d.h, pre: '' }; /* ffmpeg auto-applies EXIF rotation; only the probed size needs swapping */ dimsCache.set(id, d); }
        const tmp = out + '.tmp.jpg';
        await new Promise((ok, bad) => { const c = spawn(FFMPEG, ['-v', 'error', '-y', '-i', src, '-filter_complex', graph(d.w, d.h, W, H, d.pre), '-frames:v', '1', '-q:v', '4', '-pix_fmt', 'yuvj420p', tmp]); let err = ''; c.stderr.on('data', (b) => err += b); c.on('close', (code) => code ? bad(new Error(err.slice(-300))) : ok()); });
        fs.renameSync(tmp, out); resolve(out);
      } catch (e) { reject(e); }
    }); pump();
  }).finally(() => inflight.delete(key));
  inflight.set(key, p); return p;
}
function pump() { while (running < MAX && queue.length) { const job = queue.shift(); running++; job().finally(() => { running--; pump(); }); } }
function sendFile(req, res, file, type) {
  let st; try { st = fs.statSync(file); } catch { res.writeHead(404).end('not found'); return; }
  const range = /bytes=(\d*)-(\d*)/.exec(req.headers.range || '');
  const base = { 'Content-Type': type, 'Accept-Ranges': 'bytes', 'Cache-Control': 'no-cache' };
  if (range) {
    let s = range[1] ? Number(range[1]) : 0, e = range[2] ? Number(range[2]) : st.size - 1; if (range[1] === '' && range[2]) { s = st.size - Number(range[2]); e = st.size - 1; }
    if (s >= st.size || e < s) { res.writeHead(416, { 'Content-Range': `bytes */${st.size}` }).end(); return; }
    res.writeHead(206, { ...base, 'Content-Range': `bytes ${s}-${e}/${st.size}`, 'Content-Length': e - s + 1 }); fs.createReadStream(file, { start: s, end: e }).pipe(res);
  } else { res.writeHead(200, { ...base, 'Content-Length': st.size }); fs.createReadStream(file).pipe(res); }
}
http.createServer(async (req, res) => {
  try {
    const u = new URL(req.url, 'http://x'); const p = u.pathname;
    if (p === '/frame/health') return res.writeHead(200).end('ok');
    if (p === '/frame/manifest') { const m = loadManifest(); const s = size(); res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-cache' }); return res.end(JSON.stringify({ stamp: m.stamp, v: 1, w: s.w, h: s.h, items: m.items.map((i) => [i.id, i.video ? 1 : 0]) })); }
    let m = /^\/frame\/bg\/([A-Za-z0-9_-]+)\.jpg$/.exec(p);   // blurred bars only (screen size); the photo is drawn on top by the app
    if (m) { if (!FFMPEG || !FFPROBE) { res.writeHead(404).end('no ffmpeg'); return; } const s = size(); const f = await render(m[1], s.w, s.h); return sendFile(req, res, f, 'image/jpeg'); }
    m = /^\/frame\/photo\/([A-Za-z0-9_-]+)\.jpg$/.exec(p); // the original file, byte for byte
    if (m) return sendFile(req, res, path.join(SRC, m[1] + '.jpg'), 'image/jpeg');
    m = /^\/frame\/video\/([A-Za-z0-9_-]+)\.mp4$/.exec(p);
    if (m) return sendFile(req, res, path.join(SRC, m[1] + '.mp4'), 'video/mp4');
    res.writeHead(404).end('not found');
  } catch (e) { console.error(new Date().toISOString(), req.url, e.message); if (!res.headersSent) res.writeHead(500); res.end('error'); }
}).listen(PORT, '0.0.0.0', () => {
  console.log(`frame photo server on :${PORT}; photos in ${SRC}; ffmpeg ${FFMPEG ? 'found' : 'NOT found (side bars will be black)'}; album ${ALBUM ? 'configured' : 'not configured (serving the folder only)'}`);
  if (ALBUM) { const go = () => syncAlbum(ALBUM, SRC).catch((e) => console.error(new Date().toISOString(), 'album sync failed:', e.message)); go(); setInterval(go, SYNC_MIN * 60000); }
});
