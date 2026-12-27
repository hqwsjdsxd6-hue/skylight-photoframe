// Pulls a public iCloud shared album into a local folder (photos as <key>.jpg, videos as <key>.mp4 + poster <key>.jpg)
// and writes manifest.json. Needs Node 18+ (global fetch). No dependencies.
//
// Two kinds of shared-album links exist and both are supported:
//   classic  https://www.icloud.com/sharedalbum/#<token>        (the "sharedstreams" web endpoint)
//   newer    https://www.icloud.com/shared/<id>  or  https://photos.icloud.com/shared/album/<id>   (CloudKit)
// These are Apple's undocumented web endpoints (the ones the public-website page itself uses). They can change without notice.
const fs = require('fs'), path = require('path');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function fetchT(url, opts = {}, ms = 30000) {
  const ac = new AbortController(); const t = setTimeout(() => ac.abort(), ms);
  try { return await fetch(url, { ...opts, signal: ac.signal }); } finally { clearTimeout(t); }
}
async function retry(fn, tries = 3) {
  let last; for (let i = 0; i < tries; i++) { try { return await fn(); } catch (e) { last = e; if (e.noRetry) break; await sleep(1500 * (i + 1)); } }
  throw last;
}

function identify(link) {
  const raw = String(link || '').trim();
  let m = /photos\.icloud\.com\/shared\/album\/([A-Za-z0-9_-]+)/.exec(raw) || /icloud\.com\/shared\/([A-Za-z0-9_-]+)/.exec(raw);
  if (m) return { source: 'cloudkit', id: m[1] };
  if (/^[0-9]{4}_[A-Za-z0-9_-]{15,}$/.test(raw)) return { source: 'cloudkit', id: raw };
  const i = raw.indexOf('#'); const token = (i === -1 ? raw : raw.slice(i + 1)).trim();
  if (!/^[A-Za-z0-9]{6,}$/.test(token)) throw new Error('That does not look like an iCloud shared-album link. Expected https://www.icloud.com/sharedalbum/#... or https://www.icloud.com/shared/...');
  return { source: 'sharedstreams', id: token };
}

// ---------- classic shared albums ----------
async function ssPost(host, token, endpoint, body) {
  const res = await fetchT(`https://${host}/${token}/sharedstreams/${endpoint}`, { method: 'POST', headers: { 'Content-Type': 'application/json; charset=UTF-8', Origin: 'https://www.icloud.com' }, body: JSON.stringify(body) });
  let data = null; try { data = await res.json(); } catch (e) { /* handled by caller */ }
  return { res, data };
}
async function ssCall(token, endpoint, body) {
  return retry(async () => {
    let host = 'p23-sharedstreams.icloud.com';
    let { res, data } = await ssPost(host, token, endpoint, body);
    if (data && data['X-Apple-MMe-Host']) { host = data['X-Apple-MMe-Host']; ({ res, data } = await ssPost(host, token, endpoint, body)); } // wrong shard: Apple names the right one
    if (!res.ok) { const e = new Error(`${endpoint}: HTTP ${res.status}` + (res.status === 404 ? ' (is "Public Website" still on for this album, and is the link complete?)' : '')); if (res.status >= 400 && res.status < 500 && res.status !== 429) e.noRetry = true; throw e; }
    return data;
  });
}
const widest = (d) => Object.entries(d || {}).filter(([k]) => !/^\d+p$|^PosterFrame$/i.test(k)).sort((a, b) => Number(b[1].width || 0) - Number(a[1].width || 0))[0];
async function listSharedStreams(token) {
  const stream = await ssCall(token, 'webstream', { streamCtag: null });
  if (!stream || !Array.isArray(stream.photos)) throw new Error('Unexpected response from iCloud (endpoint format may have changed).');
  const items = [];
  for (const p of stream.photos) {
    if (!p.photoGuid) continue;
    const base = { key: p.photoGuid.replace(/[^A-Za-z0-9_-]/g, ''), caption: p.caption || null, dateCreated: p.dateCreated || p.batchDateCreated || null, guid: p.photoGuid };
    if (p.mediaAssetType === 'video') {
      const d = p.derivatives || {}; const vk = ['720p', '360p'].find((k) => d[k]); if (!vk || !d.PosterFrame) continue;
      items.push({ ...base, isVideo: true, image: { checksum: 'PosterFrame', ...d.PosterFrame }, video: { checksum: vk, ...d[vk] }, width: Number(d[vk].width) || 0, height: Number(d[vk].height) || 0 });
    } else { const b = widest(p.derivatives); if (b) items.push({ ...base, isVideo: false, image: { checksum: b[0], ...b[1] }, width: Number(b[1].width) || 0, height: Number(b[1].height) || 0 }); }
  }
  const resolve = async (need) => {
    const guids = [...new Set(need.map((i) => i.guid))], assets = {}, locs = {};
    for (let i = 0; i < guids.length; i += 25) { const d = await ssCall(token, 'webasseturls', { photoGuids: guids.slice(i, i + 25) }); Object.assign(assets, d.items || {}); Object.assign(locs, d.locations || {}); }
    return (der) => { const it = assets[der.checksum]; const l = it && locs[it.url_location]; return l && l.hosts && l.hosts[0] ? `${l.scheme || 'https'}://${l.hosts[0]}${it.url_path}` : null; };
  };
  return { items, resolve };
}

// ---------- newer shared albums (CloudKit) ----------
const CK = 'https://ckdatabasews.icloud.com/database/1/com.apple.photos.cloud/production';
async function ckPost(url, body) {
  return retry(async () => {
    const res = await fetchT(url, { method: 'POST', headers: { 'Content-Type': 'text/plain', Origin: 'https://www.icloud.com' }, body: JSON.stringify(body) });
    let data = null; try { data = await res.json(); } catch (e) { /* below */ }
    if (!res.ok || !data) { const e = new Error(`CloudKit HTTP ${res.status}`); if (res.status >= 400 && res.status < 500 && res.status !== 429) e.noRetry = true; throw e; }
    return data;
  });
}
const f = (rec, k) => (rec && rec.fields && rec.fields[k] ? rec.fields[k].value : undefined);
const asset = (rec, k) => { const v = f(rec, k); return v && v.downloadURL ? v : null; };
async function listCloudKit(id) {
  const key = encodeURIComponent(id);
  const r0 = await ckPost(`${CK}/public/records/resolve?remapEnums=true&getCurrentSyncToken=true&sharing_url_key=${key}`, { shortGUIDs: [{ value: id }] });
  const r = r0.results && r0.results[0];
  if (!r || r.serverErrorCode) throw Object.assign(new Error(`Album link not readable (${(r && (r.serverErrorCode || r.reason)) || 'no result'})`), { noRetry: true });
  const pub = r.anonymousPublicAccess;
  if (!pub || !pub.token || r.requireAppleLogin) throw new Error('This album needs Apple sign-in. Turn on "Public Website" in the album\'s sharing settings in Photos.');
  const part = String(pub.databasePartition || 'https://ckdatabasews.icloud.com').replace(/:443$/, '');
  const url = `${part}/database/1/com.apple.photos.cloud/production/shared/records/query?remapEnums=true&getCurrentSyncToken=true&sharing_url_key=${key}&publicAccessAuthToken=${encodeURIComponent(pub.token)}`;
  const masters = new Map(), assets = [];
  for (let rank = 0, guard = 0; guard < 200; guard++) {
    const d = await ckPost(url, { query: { recordType: 'CPLAssetAndMasterByAddedDate', filterBy: [
      { fieldName: 'direction', comparator: 'EQUALS', fieldValue: { value: 'ASCENDING', type: 'STRING' } },
      { fieldName: 'startRank', comparator: 'EQUALS', fieldValue: { value: rank, type: 'INT64' } }] }, zoneID: r.zoneID, resultsLimit: 200 });
    let got = 0; for (const rec of d.records || []) { if (rec.recordType === 'CPLMaster') { masters.set(rec.recordName, rec); got++; } else if (rec.recordType === 'CPLAsset') assets.push(rec); }
    if (!got) break; rank += got;
  }
  const items = [];
  for (const a of assets) {
    if (f(a, 'isHidden') === 1 || f(a, 'trashReason')) continue;
    const ref = f(a, 'masterRef'); const m = ref && masters.get(ref.recordName); if (!m) continue;
    const type = String(f(m, 'itemType') || ''), isVideo = /movie|video|mpeg|quicktime/i.test(type);
    const w = Number(f(m, 'resOriginalWidth')) || 0, h = Number(f(m, 'resOriginalHeight')) || 0;
    const rotated = Number(f(a, 'orientation') || f(m, 'originalOrientation') || 1) >= 5;
    const date = f(a, 'assetDate') || f(m, 'originalCreationDate') || f(a, 'addedDate');
    const base = { key: 'ck-' + String(m.recordName).replace(/\+/g, '-').replace(/\//g, '_').replace(/[^A-Za-z0-9_=-]/g, ''), caption: null, dateCreated: date ? new Date(Number(date)).toISOString() : null };
    const edited = isVideo ? null : asset(a, 'resJPEGFullRes'); // a photo edited in Photos keeps its edited JPEG on the asset record
    const ew = edited ? Number(f(a, 'resJPEGFullWidth')) || 0 : 0, eh = edited ? Number(f(a, 'resJPEGFullHeight')) || 0 : 0;
    const img = (edited && ew && eh && edited) || (/jpeg|png/i.test(type) && asset(m, 'resOriginalRes')) || asset(m, 'resJPEGFullRes') || asset(m, 'resJPEGLargeRes') || asset(m, 'resJPEGMedRes') || asset(m, 'resJPEGThumbRes');
    if (!img) continue;
    const dims = img === edited ? { width: ew, height: eh } : rotated ? { width: h, height: w } : { width: w, height: h };
    const image = { url: img.downloadURL, ...dims };
    if (isVideo) { const v = asset(m, 'resVidMedRes') || asset(m, 'resVidSmallRes') || asset(m, 'resVidFullRes'); if (!v) continue; items.push({ ...base, isVideo: true, image, video: { url: v.downloadURL }, ...dims }); }
    else items.push({ ...base, isVideo: false, image, ...dims });
  }
  return { items, resolve: async () => (der) => (der.url ? String(der.url).replace('${f}', 'item') : null) };
}

// ---------- download + manifest ----------
const isJpeg = (b) => b.length > 4 && b[0] === 0xff && b[1] === 0xd8;
const isMp4 = (b) => b.length > 12 && b.toString('latin1', 4, 8) === 'ftyp';
async function download(url, kind) {
  const res = await retry(async () => { const r = await fetchT(url, {}, kind === 'video' ? 300000 : 60000); if (!r.ok) throw Object.assign(new Error('HTTP ' + r.status), { noRetry: r.status < 500 }); return r; }, 2);
  const buf = Buffer.from(await res.arrayBuffer());
  if (kind === 'video' ? !isMp4(buf) : !isJpeg(buf)) throw new Error(`not a valid ${kind} (HEIC originals are skipped; Apple's JPEG renditions are used when available)`);
  return buf;
}
function writeAtomic(file, data) { const t = file + '.tmp'; fs.writeFileSync(t, data); fs.renameSync(t, file); }

async function syncAlbum(link, dir, log = console.log) {
  fs.mkdirSync(dir, { recursive: true });
  const ident = identify(link);
  const album = ident.source === 'cloudkit' ? await listCloudKit(ident.id) : await listSharedStreams(ident.id);
  if (!album.items.length) throw new Error('The album listing came back empty; keeping the current photos.');
  const need = album.items.filter((it) => !fs.existsSync(path.join(dir, it.key + '.jpg')) || (it.isVideo && !fs.existsSync(path.join(dir, it.key + '.mp4'))));
  const urlFor = need.length ? await album.resolve(need) : null;
  let fail = 0;
  for (const it of need) {
    try {
      if (!fs.existsSync(path.join(dir, it.key + '.jpg'))) { const u = urlFor(it.image); if (!u) throw new Error('no download URL'); writeAtomic(path.join(dir, it.key + '.jpg'), await download(u, 'image')); }
      if (it.isVideo && !fs.existsSync(path.join(dir, it.key + '.mp4'))) { const u = urlFor(it.video); if (!u) throw new Error('no video URL'); writeAtomic(path.join(dir, it.key + '.mp4'), await download(u, 'video')); }
    } catch (e) { fail++; log(`skip ${it.key}: ${e.message}`); }
  }
  const have = album.items.filter((it) => fs.existsSync(path.join(dir, it.key + '.jpg')) && (!it.isVideo || fs.existsSync(path.join(dir, it.key + '.mp4'))));
  const manifest = have.map((it) => ({ file: it.key + '.jpg', width: it.width, height: it.height, caption: it.caption, dateCreated: it.dateCreated, ...(it.isVideo ? { video: it.key + '.mp4', type: 'video' } : {}) }));
  const prev = (() => { try { return JSON.stringify(JSON.parse(fs.readFileSync(path.join(dir, 'manifest.json'), 'utf8')).map((x) => x.file).sort()); } catch (e) { return ''; } })();
  if (JSON.stringify(manifest.map((x) => x.file).sort()) !== prev) writeAtomic(path.join(dir, 'manifest.json'), JSON.stringify(manifest)); // only touch the file when the album changed (its mtime is the change stamp)
  const keep = new Set(); for (const it of have) { keep.add(it.key + '.jpg'); if (it.isVideo) keep.add(it.key + '.mp4'); }
  for (const fn of fs.readdirSync(dir)) if (/\.(jpg|mp4)$/.test(fn) && !keep.has(fn) && have.length > 0) fs.unlinkSync(path.join(dir, fn));
  log(`album synced: ${have.length} items (${need.length} new, ${fail} failed)`);
  return { count: have.length, added: need.length - fail, failed: fail };
}
module.exports = { syncAlbum, identify, _list: { listSharedStreams, listCloudKit }, _download: download };
