// APK metadata reader (package, version, label, icon, category) shared by the R2 inbox automation.
import JSZip from 'jszip';

/* Minimal binary AndroidManifest (AXML) reader for package, version and label. */
function readAxmlStringPool(buf, dv, off) {
  const u16 = o => dv.getUint16(o, true);
  const u32 = o => dv.getUint32(o, true);
  const count = u32(off + 8);
  const flags = u32(off + 16);
  const stringsStart = u32(off + 20);
  const utf8 = (flags & 0x100) !== 0;
  const base = off + stringsStart;
  const out = [];
  for (let i = 0; i < count; i++) {
    const so = base + u32(off + 28 + i * 4);
    if (so < 0 || so >= buf.length) { out.push(''); continue; }
    try {
      if (utf8) {
        let p = so;
        let len = buf[p++]; if (len & 0x80) len = ((len & 0x7f) << 8) | buf[p++];
        let byteLen = buf[p++]; if (byteLen & 0x80) byteLen = ((byteLen & 0x7f) << 8) | buf[p++];
        out.push(new TextDecoder('utf-8').decode(buf.subarray(p, p + byteLen)));
      } else {
        let p = so;
        let len = u16(p); p += 2;
        if (len & 0x8000) { len = ((len & 0x7fff) << 16) | u16(p); p += 2; }
        let s = '';
        for (let k = 0; k < len; k++) { s += String.fromCharCode(u16(p)); p += 2; }
        out.push(s);
      }
    } catch (_) { out.push(''); }
  }
  return out;
}
function parseAxml(buf) {
  const dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  const u16 = o => dv.getUint16(o, true);
  const u32 = o => dv.getUint32(o, true);
  let off = 0;
  let strings = [];
  let resIds = [];
  const result = { packageName: '', versionName: '', versionNameResId: 0, versionCode: 0, label: '', labelResId: 0, iconResId: 0, roundIconResId: 0, anyIconResId: 0, appCategory: -1, minSdk: 0, targetSdk: 0 };
  let manifestSeen = false;
  while (off + 8 <= buf.length) {
    const type = u16(off);
    const size = u32(off + 4);
    if (size < 8) break;
    if (type === 0x0003) { off += u16(off + 2); continue; } // XML document header: children follow it
    if (type === 0x0001) {
      strings = readAxmlStringPool(buf, dv, off);
    } else if (type === 0x0180) {
      const n = Math.max(0, Math.floor((size - u16(off + 2)) / 4));
      resIds = [];
      for (let i = 0; i < n; i++) resIds.push(u32(off + u16(off + 2) + i * 4));
    } else if (type === 0x0102) {
      const nameIdx = u32(off + 20);
      const elName = strings[nameIdx] || '';
      const attrStart = u16(off + 24);
      const attrSize = u16(off + 26);
      const attrCount = u16(off + 28);
      const attrsBase = off + 16 + attrStart;
      const attrs = {};
      for (let i = 0; i < attrCount; i++) {
        const a = attrsBase + i * attrSize;
        if (a + 20 > buf.length) break;
        const aNameIdx = u32(a + 4);
        const aName = strings[aNameIdx] || '';
        const rawValue = u32(a + 8);
        const dataType = buf[a + 15];
        const data = u32(a + 16);
        const resId = resIds[aNameIdx] || 0;
        let strVal = '';
        let intVal = 0;
        if (dataType === 0x03) strVal = strings[data] || '';
        else if (dataType === 0x01 && rawValue !== 0xffffffff && rawValue < strings.length) strVal = ''; // resource reference: not a literal
        if (dataType === 0x10 || dataType === 0x11) intVal = data;
        else if (dataType === 0x1f) intVal = data ? 1 : 0;
        attrs[aName] = { name: aName, resId, strVal, intVal, dataType, data };
        if ((resId === 0x01010002 || aName === 'icon') && dataType === 0x01 && data && !result.anyIconResId) result.anyIconResId = data >>> 0;
      }
      if (elName === 'manifest' && !manifestSeen) {
        manifestSeen = true;
        const pkg = attrs['package'];
        if (pkg && pkg.strVal) result.packageName = pkg.strVal;
        let major = 0;
        Object.values(attrs).forEach(at => {
          if (at.resId === 0x0101021b || at.name === 'versionCode') result.versionCode = at.intVal || result.versionCode;
          if (at.resId === 0x01010576 || at.name === 'versionCodeMajor') major = at.intVal || 0;
          if (at.resId === 0x0101021c || at.name === 'versionName') {
            if (at.strVal) result.versionName = at.strVal;
            else if (at.dataType === 0x01 && at.data && !result.versionNameResId) result.versionNameResId = at.data >>> 0;
          }
        });
        if (major > 0) result.versionCode = major * 4294967296 + (result.versionCode || 0);
      } else if (elName === 'uses-sdk') {
        Object.values(attrs).forEach(at => {
          if (at.resId === 0x0101020c || at.name === 'minSdkVersion') if (at.intVal > 0) result.minSdk = at.intVal;
          if (at.resId === 0x01010270 || at.name === 'targetSdkVersion') if (at.intVal > 0) result.targetSdk = at.intVal;
        });
      } else if (elName === 'application') {
        Object.values(attrs).forEach(at => {
          if (at.resId === 0x01010001 || at.name === 'label') {
            if (at.strVal && !result.label) result.label = at.strVal;
            if (at.dataType === 0x01 && at.data && !result.labelResId) result.labelResId = at.data >>> 0;
          }
          if ((at.resId === 0x01010002 || at.name === 'icon') && at.dataType === 0x01 && at.data && !result.iconResId) result.iconResId = at.data >>> 0;
          if ((at.resId === 0x0101052c || at.name === 'roundIcon') && at.dataType === 0x01 && at.data && !result.roundIconResId) result.roundIconResId = at.data >>> 0;
          if (at.name === 'appCategory' && (at.dataType === 0x10 || at.dataType === 0x11)) result.appCategory = at.intVal;
        });
      }
    }
    off += size;
  }
  if (!result.iconResId) result.iconResId = result.roundIconResId || result.anyIconResId || 0;
  return result;
}
const ICON_DENSITY = d => { if (!d || d === 0xffff || d === 0xfffe) return 0; return d; };
/** Reads resources.arsc and returns a map: resource id -> [{path, density}] for file-backed values (drawables, mipmaps, xml). */
function parseArscPaths(buf) {
  const dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  const u16 = o => dv.getUint16(o, true);
  const u32 = o => dv.getUint32(o, true);
  const map = new Map();
  let off = buf.length >= 8 && u16(0) === 0x0002 ? Math.max(12, u16(2)) : 0;
  let globalStrings = [];
  const packages = [];
  while (off + 8 <= buf.length) {
    const type = u16(off);
    const size = u32(off + 4);
    if (size < 8) break;
    if (type === 0x0001) globalStrings = readAxmlStringPool(buf, dv, off);
    else if (type === 0x0200) packages.push(off);
    off += size;
  }
  packages.forEach(pkgOff => {
    const pkgId = u32(pkgOff + 8);
    let p = pkgOff + u16(pkgOff + 2);
    const pkgEnd = Math.min(buf.length, pkgOff + u32(pkgOff + 4));
    while (p + 8 <= pkgEnd) {
      const t = u16(p);
      const sz = u32(p + 4);
      if (sz < 8) break;
      if (t === 0x0201) {
        const hs = u16(p + 2);
        const typeId = buf[p + 8];
        const flags = buf[p + 9];
        const entryCount = u32(p + 12);
        const entriesStart = u32(p + 16);
        const density = u16(p + 20 + 14);
        const sparse = (flags & 0x01) !== 0;
        const offset16 = (flags & 0x02) !== 0;
        const items = [];
        if (sparse) {
          for (let i = 0; i < entryCount; i++) items.push([u16(p + hs + i * 4), u16(p + hs + i * 4 + 2) * 4]);
        } else {
          for (let i = 0; i < entryCount; i++) {
            let ofs;
            if (offset16) { const v = u16(p + hs + i * 2); ofs = v === 0xffff ? -1 : v * 4; }
            else { const v = u32(p + hs + i * 4); ofs = v === 0xffffffff ? -1 : v; }
            if (ofs >= 0) items.push([i, ofs]);
          }
        }
        items.forEach(([idx, ofs]) => {
          const e = p + entriesStart + ofs;
          if (e + 8 > buf.length) return;
          const eSize = u16(e);
          const eFlags = u16(e + 2);
          if (eFlags & 0x0001) return; // bag / complex entry: not a file
          const v = e + eSize;
          if (v + 8 > buf.length) return;
          const dataType = buf[v + 3];
          const data = u32(v + 4);
          const resId = (((pkgId & 0xff) << 24) | ((typeId & 0xff) << 16) | (idx & 0xffff)) >>> 0;
          if (dataType === 0x03) {
            const path = globalStrings[data];
            if (!path || /\.\./.test(path)) return;
            if (!map.has(resId)) map.set(resId, []);
            map.get(resId).push({ path, density });
          } else if (dataType === 0x01 && data) {
            if (!map.has(resId)) map.set(resId, []);
            map.get(resId).push({ ref: data >>> 0, density });
          }
        });
      }
      p += sz;
    }
  });
  return map;
}
/** Finds the drawable resource id used by an adaptive icon XML (foreground, or any drawable reference). */
function findAdaptiveIconRef(buf) {
  const dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  const u16 = o => dv.getUint16(o, true);
  const u32 = o => dv.getUint32(o, true);
  let off = 0;
  let strings = [];
  let resIds = [];
  let anyRef = 0;
  while (off + 8 <= buf.length) {
    const type = u16(off);
    const size = u32(off + 4);
    if (size < 8) break;
    if (type === 0x0001) strings = readAxmlStringPool(buf, dv, off);
    else if (type === 0x0180) {
      const n = Math.max(0, Math.floor((size - u16(off + 2)) / 4));
      resIds = [];
      for (let i = 0; i < n; i++) resIds.push(u32(off + u16(off + 2) + i * 4));
    } else if (type === 0x0102) {
      const elName = strings[u32(off + 20)] || '';
      const attrStart = u16(off + 24);
      const attrSize = u16(off + 26);
      const attrCount = u16(off + 28);
      const base = off + 16 + attrStart;
      for (let i = 0; i < attrCount; i++) {
        const a = base + i * attrSize;
        if (a + 20 > buf.length) break;
        const nameIdx = u32(a + 4);
        const aName = strings[nameIdx] || '';
        const dataType = buf[a + 15];
        const data = u32(a + 16);
        if (dataType !== 0x01 || !data) continue;
        const resId = resIds[nameIdx] || 0;
        if ((elName === 'foreground' || elName === 'background' || elName === 'monochrome') && (aName === 'drawable' || resId === 0x01010199)) return data >>> 0;
        if (!anyRef) anyRef = data >>> 0;
      }
    }
    off += size;
  }
  return anyRef;
}
function resolveArscString(arsc, resId, depth) {
  if (!resId || depth > 4) return '';
  const vals = arsc.get(resId) || [];
  for (const v of vals) {
    if (v.path && v.path.length <= 80 && !/^res\//.test(v.path) && !/\.(xml|png|webp)$/i.test(v.path)) return v.path;
  }
  for (const v of vals) {
    if (v.ref) { const s = resolveArscString(arsc, v.ref, depth + 1); if (s) return s; }
  }
  return '';
}
async function resolveApkIcon(zip, arsc, iconResId) {
  const paths = (iconResId && arsc.get(iconResId)) || [];
  const raster = [];
  const xmls = [];
  paths.forEach(p => { if (/\.(png|webp)$/i.test(p.path)) raster.push(p); else if (/\.xml$/i.test(p.path)) xmls.push(p); });
  if (!raster.length && xmls.length) {
    xmls.sort((a, b) => ICON_DENSITY(b.density) - ICON_DENSITY(a.density));
    for (const x of xmls) {
      const entry = zip.file(x.path);
      if (!entry) continue;
      try {
        const ref = findAdaptiveIconRef(await entry.async('uint8array'));
        const sub = (ref && arsc.get(ref)) || [];
        sub.forEach(p => { if (/\.(png|webp)$/i.test(p.path)) raster.push(p); });
        if (raster.length) break;
      } catch (_) { /* try the next one */ }
    }
  }
  if (!raster.length) return null;
  raster.sort((a, b) => ICON_DENSITY(b.density) - ICON_DENSITY(a.density));
  for (const p of raster) {
    const entry = zip.file(p.path);
    if (!entry) continue;
    const bytes = await entry.async('uint8array');
    if (bytes.length) return { bytes: bytes, ext: /\.png$/i.test(p.path) ? 'png' : 'webp', name: p.path };
  }
  return null;
}
function pickApkIconEntry(zip) {
  const entries = Object.values(zip.files).filter(f => !f.dir && /^res\/(mipmap|drawable)[^/]*\/[^/]+\.(png|webp)$/i.test(f.name));
  if (!entries.length) return null;
  const densityScore = n => /xxxhdpi/.test(n) ? 6 : /xxhdpi/.test(n) ? 5 : /xhdpi/.test(n) ? 4 : /hdpi/.test(n) ? 3 : /mdpi/.test(n) ? 2 : 1;
  const nameScore = n => {
    const base = n.split('/').pop().toLowerCase();
    let s = 0;
    if (/^ic_launcher(_round)?\.(png|webp)$/.test(base)) s += 100;
    else if (/launcher|app_?icon|^icon\./.test(base)) s += 60;
    else if (/ic_launcher/.test(base)) s += 40;
    if (/foreground/.test(base)) s -= 25;
    if (/background/.test(base)) s -= 30;
    if (/notification|status|small|badge|splash|banner/.test(base)) s -= 60;
    if (/\.png$/.test(base)) s += 5;
    return s;
  };
  entries.sort((a, b) => (nameScore(b.name) - nameScore(a.name)) || (densityScore(b.name) - densityScore(a.name)));
  return entries[0];
}
async function parseApkBytes(bytes) {
  let meta = { packageName: '', versionName: '', versionCode: 0, label: '' };
  try {
    const zip = await JSZip.loadAsync(bytes);
    const entry = zip.file('AndroidManifest.xml');
    if (!entry) throw new Error('No AndroidManifest.xml in APK');
    const manifest = await entry.async('uint8array');
    meta = parseAxml(manifest);
  } catch (err) {
    // Fallback: scan manifest bytes for a package-like string.
    try {
      const zip = await JSZip.loadAsync(bytes);
      const entry = zip.file('AndroidManifest.xml');
      if (entry) {
        const manifest = await entry.async('uint8array');
        const text = new TextDecoder('utf-16le', { fatal: false }).decode(manifest) + new TextDecoder('utf-8', { fatal: false }).decode(manifest);
        const pkg = text.match(/\b([a-z][a-z0-9_]+(?:\.[a-z][a-z0-9_]+){2,})\b/i);
        if (pkg) meta.packageName = pkg[1];
        const ver = text.match(/\b(\d+\.\d+(?:\.\d+)*)\b/);
        if (ver) meta.versionName = ver[1];
      }
    } catch (_) { /* ignore */ }
  }
  return meta;
}
export async function parseApkBundle(bytes) {
  const meta = await parseApkBytes(bytes);
  let icon = null;
  let gameEngine = false;
  try {
    const zip = await JSZip.loadAsync(bytes);
    try { gameEngine = Object.keys(zip.files).some(n => /libunity\.so|libil2cpp\.so|libUE4\.so|libcocos2d|libgodot|assets\/bin\/Data\//i.test(n)); } catch (_) {}
    let arsc = null;
    try {
      const resEntry = zip.file('resources.arsc');
      if (resEntry) arsc = parseArscPaths(await resEntry.async('uint8array'));
    } catch (_) { arsc = null; }
    if (arsc && !meta.label && meta.labelResId) {
      const v = resolveArscString(arsc, meta.labelResId, 0);
      if (v) meta.label = v;
    }
    if (arsc && !meta.versionName && meta.versionNameResId) {
      const v = resolveArscString(arsc, meta.versionNameResId, 0);
      if (v) meta.versionName = v;
    }
    const iconId = meta.iconResId || meta.roundIconResId || meta.anyIconResId || 0;
    if (arsc && iconId) icon = await resolveApkIcon(zip, arsc, iconId);
    if (!icon) {
      const entry = pickApkIconEntry(zip);
      if (entry) {
        const iconBytes = await entry.async('uint8array');
        icon = { bytes: iconBytes, ext: /\.png$/i.test(entry.name) ? 'png' : 'webp', name: entry.name };
      }
    }
  } catch (_) { /* icon stays empty */ }
  return { meta: meta, icon: icon, gameEngine: gameEngine };
}
const CATEGORY_KEYWORDS = {
  Games: ['game', 'games', 'gaming', 'pubg', 'bgmi', 'free fire', 'freefire', 'minecraft', 'gta', 'clash', 'subway surf', 'candy crush', 'racing', 'football', 'cricket', 'fifa', 'efootball', 'nfs', 'need for speed', 'zombie', 'pokemon', 'roblox', 'brawl', 'stardew', 'terraria', 'asphalt', 'mortal kombat', 'tekken', 'dragon ball', 'rpg', 'mmo', 'arcade', 'puzzle', 'solitaire', 'chess', 'ludo', 'casino', 'slot', 'tower defense', 'battle royale', 'survival', 'horror', 'fps', 'sniper', 'shooter', 'among us', 'call of duty', 'simulator', 'tycoon', 'idle', 'sudoku', 'board game', 'sandbox', 'earn to die', 'earntodie', 'temple run', 'hill climb', 'angry birds', 'fruit ninja', 'geometry dash', 'dream league', 'mobile legends', 'granny', 'mario', 'sonic', 'ben 10', 'supercell', 'gameloft', 'rovio', 'mojang', 'rockstargames', 'miniclip', 'outfit7'],
  Entertainment: ['music', 'spotify', 'video', 'movie', 'movies', 'netflix', 'youtube', 'prime video', 'hotstar', 'anime', 'manga', 'comic', 'tv', 'live tv', 'stream', 'streaming', 'podcast', 'radio', 'photo', 'camera', 'selfie', 'wallpaper', 'ringtone', 'shorts', 'reels', 'tiktok', 'instagram', 'facebook', 'snapchat', 'twitter', 'reddit', 'discord', 'whatsapp', 'telegram', 'messenger', 'chat', 'social', 'dating', 'karaoke', 'lyrics', 'saavn', 'gaana', 'wynk', 'mx player', 'vlc', 'cartoon', 'story', 'novel', 'ebook', 'audiobook'],
  Tools: ['vpn', 'file manager', 'cleaner', 'clean', 'booster', 'scanner', 'editor', 'converter', 'downloader', 'browser', 'keyboard', 'launcher', 'gallery', 'calendar', 'calculator', 'notes', 'recorder', 'screen recorder', 'root', 'magisk', 'terminal', 'adb', 'shizuku', 'battery', 'wifi', 'network', 'proxy', 'dns', 'torrent', 'zip', 'rar', 'pdf', 'translator', 'translate', 'clock', 'weather', 'flashlight', 'compass', 'assistant', 'utility', 'xposed', 'lucky patcher', 'uninstaller', 'backup', 'antivirus', 'security', 'password', 'vault', 'gps', 'speed test', 'file', 'manager'],
};
/** Guesses the release category from the APK: android:appCategory, a game engine inside the APK, then name/package keywords. */
export function detectCategory(meta, fileName, gameEngine) {
  const m = meta || {};
  const byAppCategory = { 0: 'Games', 1: 'Entertainment', 2: 'Entertainment', 3: 'Entertainment', 4: 'Entertainment', 5: 'Entertainment', 6: 'Tools', 7: 'Tools', 8: 'Tools' };
  if (Number.isInteger(m.appCategory) && m.appCategory >= 0 && byAppCategory[m.appCategory]) {
    return { category: byAppCategory[m.appCategory], reason: 'from the APK category tag', weak: false };
  }
  const label = (m.label || '').toLowerCase();
  const pkg = (m.packageName || '').toLowerCase();
  const file = (fileName || '').toLowerCase();
  const nameText = (file + ' ' + label).replace(/[._-]+/g, ' ');
  if (/\bwidget\b|kwgt|klwp|icon pack/.test(nameText + ' ' + pkg)) return { category: 'Widgets', reason: 'from the name', weak: false };
  const scores = { Games: gameEngine ? 4 : 0, Entertainment: 0, Tools: 0 };
  Object.keys(CATEGORY_KEYWORDS).forEach(cat => {
    CATEGORY_KEYWORDS[cat].forEach(k => {
      if (nameText.includes(k)) scores[cat] += 2;
      else if (pkg.includes(k.replace(/\s+/g, ''))) scores[cat] += 1;
    });
  });
  if (/\.(games?|arcade)(\.|$)|game\./.test(pkg)) scores.Games += 3;
  const ranked = Object.keys(scores).map(c => [c, scores[c]]).sort((a, b) => b[1] - a[1]);
  if (ranked[0][1] <= 0) {
    const fallback = gameEngine ? 'Games' : 'Tools';
    return { category: fallback, reason: 'default guess', weak: true };
  }
  return { category: ranked[0][0], reason: gameEngine && ranked[0][0] === 'Games' ? 'from the game engine in the APK' : 'from the name and package', weak: ranked[0][1] <= 1 };
}
