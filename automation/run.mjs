#!/usr/bin/env node
// Kinetix Mods: publish APK files dropped into the Cloudflare R2 inbox/ folder to the GitHub catalog.
// Flow: list inbox/ -> parse APK (name, package, version, icon, category) -> put assets to R2 ->
// upsert the release in catalog.json on GitHub -> delete the processed inbox objects.
import { readFileSync, appendFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import {
  S3Client, ListObjectsV2Command, GetObjectCommand, PutObjectCommand, DeleteObjectsCommand, HeadObjectCommand,
} from '@aws-sdk/client-s3';
import { parseApkBundle, detectCategory } from './apk_meta.mjs';
import gplay from 'google-play-scraper';

const HERE = dirname(fileURLToPath(import.meta.url));
const CATEGORIES = ['Games', 'Tools', 'Entertainment', 'Widgets'];
const MAX_APK_MB = Number(process.env.MAX_APK_MB || 10240);
const DRY_RUN = /^(1|true|yes)$/i.test(process.env.DRY_RUN || '');
const INGEST_URL = (process.env.INGEST_URL || '').trim();
const SIDECAR_URL = (process.env.SIDECAR_URL || '').trim();
const AI_PROVIDER = (process.env.AI_PROVIDER || 'gemini').toLowerCase();
const GEMINI_API_KEY = (process.env.GEMINI_API_KEY || '').trim();
const OPENROUTER_API_KEY = (process.env.OPENROUTER_API_KEY || '').trim();
const GEMINI_MODEL = (process.env.GEMINI_MODEL || 'gemini-2.5-flash').trim();
const OPENROUTER_MODEL = (process.env.OPENROUTER_MODEL || 'nvidia/nemotron-3.5-lightning:free').trim();
const logLines = [];
function log(msg) { const line = String(msg); logLines.push(line); console.log(line); }
function writeSummary() {
  if (!process.env.GITHUB_STEP_SUMMARY) return;
  try { appendFileSync(process.env.GITHUB_STEP_SUMMARY, logLines.join('\n') + '\n'); } catch (_) { /* ignore */ }
}

function loadConfig() {
  const cfg = JSON.parse(readFileSync(join(HERE, 'config.json'), 'utf8'));
  if (process.env.GITHUB_REPOSITORY) {
    const [owner, repo] = process.env.GITHUB_REPOSITORY.split('/');
    if (owner && repo) { cfg.owner = owner; cfg.repo = repo; }
  }
  if (process.env.PUBLIC_BASE_URL) cfg.publicBaseUrl = process.env.PUBLIC_BASE_URL;
  if (process.env.CATALOG_PATH) cfg.catalogPath = process.env.CATALOG_PATH;
  if (process.env.INBOX_PREFIX) cfg.inboxPrefix = process.env.INBOX_PREFIX;
  return cfg;
}

function slugify(s) {
  return String(s || '').toLowerCase().trim().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 48) || 'release';
}
function maskToken(t) { return t ? t.slice(0, 4) + '…' : ''; }
function encodeKey(key) { return String(key).split('/').map(encodeURIComponent).join('/'); }
function publicUrl(base, key) { return String(base).replace(/\/+$/, '') + '/' + encodeKey(key); }
function formatSize(bytes) {
  if (!Number.isFinite(bytes) || bytes <= 0) return '';
  if (bytes >= 1024 * 1024 * 1024) return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
  if (bytes >= 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
  return Math.max(1, Math.round(bytes / 1024)) + ' KB';
}
function extOf(key, fallback) {
  const m = String(key || '').toLowerCase().match(/\.([a-z0-9]{2,5})$/);
  return m ? m[1] : fallback;
}
function contentTypeFor(key) {
  const e = extOf(key, '');
  if (e === 'apk') return 'application/vnd.android.package-archive';
  if (e === 'png') return 'image/png';
  if (e === 'webp') return 'image/webp';
  if (e === 'jpg' || e === 'jpeg') return 'image/jpeg';
  if (e === 'gif') return 'image/gif';
  return 'application/octet-stream';
}
function baseName(key) {
  const last = String(key).split('/').pop() || '';
  return last.replace(/\.apk$/i, '').replace(/[._-]+/g, ' ').replace(/\s+/g, ' ').trim();
}
// Best-effort map from a Play Store "Android version" string (e.g. "7.0") to an API level.
function androidVersionToMinSdk(v) {
  const s = String(v || '').trim().toLowerCase();
  const m = s.match(/(\d+(?:\.\d+)?)/);
  if (!m) return 0;
  const n = parseFloat(m[1]);
  if (!Number.isFinite(n)) return 0;
  const map = [[5,21],[6,23],[7,24],[8,26],[9,28],[10,29],[11,30],[12,31],[12.1,32],[13,33],[14,34],[15,35],[16,36]];
  // find the closest not-greater entry
  let best = 0;
  for (const [ver, api] of map) { if (n >= ver && api > best) best = api; }
  return best;
}
function sidecarKeyFor(apkKey) { return apkKey.replace(/\.apk$/i, '.json'); }
function isHttp(s) { return /^https?:\/\//i.test(String(s || '').trim()); }

async function streamToBytes(body) {
  if (!body) return Buffer.alloc(0);
  if (typeof body.transformToByteArray === 'function') return Buffer.from(await body.transformToByteArray());
  const chunks = [];
  for await (const c of body) chunks.push(Buffer.from(c));
  return Buffer.concat(chunks);
}

async function bodyText(res) {
  try { return await res.text(); } catch (_) { return ''; }
}
async function ghError(res) {
  let msg = 'HTTP ' + res.status;
  try { const j = JSON.parse(await bodyText(res)); if (j && j.message) msg += ' — ' + j.message; } catch (_) {}
  return msg;
}

function makeGitHub(cfg) {
  const apiBase = (process.env.GITHUB_API_BASE || 'https://api.github.com').replace(/\/+$/, '');
  const token = (process.env.GITHUB_TOKEN || '').trim();
  const repoBase = apiBase + '/repos/' + encodeURIComponent(cfg.owner) + '/' + encodeURIComponent(cfg.repo);
  const catPath = String(cfg.catalogPath || 'catalog.json').replace(/^\/+/, '').split('/').map(encodeURIComponent).join('/');
  const headers = { Accept: 'application/vnd.github+json' };
  if (token) headers.Authorization = 'Bearer ' + token;

  async function readCatalog() {
    const res = await fetch(repoBase + '/contents/' + catPath + '?ref=' + encodeURIComponent(cfg.branch), { headers });
    if (res.status === 404) return { data: { apps: [] }, sha: null };
    if (!res.ok) throw new Error('GitHub read failed: ' + await ghError(res));
    const j = await res.json();
    const text = Buffer.from(String(j.content || '').replace(/\s/g, ''), 'base64').toString('utf8');
    const parsed = JSON.parse(text || '{}');
    const apps = Array.isArray(parsed) ? parsed : (Array.isArray(parsed.apps) ? parsed.apps : []);
    return { data: { ...(Array.isArray(parsed) ? {} : parsed), apps }, sha: j.sha || null };
  }
  async function writeCatalog(apps, sha, message) {
    const text = JSON.stringify({ apps }, null, 2) + '\n';
    const body = { message, content: Buffer.from(text, 'utf8').toString('base64'), branch: cfg.branch };
    if (sha) body.sha = sha;
    const res = await fetch(repoBase + '/contents/' + catPath, {
      method: 'PUT', headers: { ...headers, 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    });
    if (!res.ok) { const err = new Error('GitHub write failed: ' + await ghError(res)); err.status = res.status; throw err; }
    return res.json();
  }
  return { readCatalog, writeCatalog, token };
}

function upsertApp(apps, incoming, existing) {
  if (existing) {
    const keep = (k) => existing[k] !== undefined && existing[k] !== null && existing[k] !== '' &&
      !(Array.isArray(existing[k]) && !existing[k].length);
    const merged = { ...existing };
    for (const k of ['name', 'packageName', 'version', 'versionCode', 'minSdk', 'size', 'iconUrl', 'apkUrl', 'updatedAt', 'platform']) {
      if (incoming[k] !== undefined && incoming[k] !== '' && incoming[k] !== null) merged[k] = incoming[k];
    }
    for (const k of ['category', 'sourceBadge', 'author', 'modFeatures', 'changelog', 'description', 'bannerUrl', 'screenshots']) {
      if (incoming[k] !== undefined && incoming[k] !== null && incoming[k] !== '' &&
        !(Array.isArray(incoming[k]) && !incoming[k].length)) merged[k] = incoming[k];
      else if (keep(k)) merged[k] = existing[k];
    }
    merged.id = existing.id;
    return merged;
  }
  return incoming;
}
function uniqueId(base, apps) {
  let id = base; let n = 2;
  while (apps.some(a => a.id === id)) { id = base + '-' + n; n++; }
  return id;
}

function htmlToText(s) {
  return String(s || '')
    .replace(/<br\s*\/?>/gi, '\n').replace(/<\/p>/gi, '\n\n').replace(/<[^>]+>/g, '')
    .replace(/&amp;/g, '&').replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>')
    .replace(/\n{3,}/g, '\n\n').trim();
}

/** Fetches public store listing data (icon, screenshots, banner, description, Android version) from Google Play. */
async function fetchPlayMeta(packageName) {
  try {
    const a = await gplay.app({ appId: packageName, lang: 'en', country: 'us' });
    if (!a) return null;
    return {
      title: String(a.title || '').trim(),
      description: htmlToText(a.description || a.summary || ''),
      icon: String(a.icon || '').trim(),
      screenshots: (Array.isArray(a.screenshots) ? a.screenshots : []).map(s => String(s).trim()).filter(Boolean),
      banner: String(a.headerImage || '').trim(),
      androidVersion: String(a.androidVersionText || a.androidVersion || '').trim(),
    };
  } catch (e) {
    log('  Play Store lookup failed: ' + e.message);
    return null;
  }
}

async function callGemini(prompt, model, key) {
  const url = 'https://generativelanguage.googleapis.com/v1beta/models/' + encodeURIComponent(model) + ':generateContent?key=' + encodeURIComponent(key);
  const res = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ contents: [{ parts: [{ text: prompt }] }] }) });
  if (!res.ok) throw new Error('Gemini HTTP ' + res.status + ': ' + (await res.text()).slice(0, 200));
  const j = await res.json();
  const text = j && j.candidates && j.candidates[0] && j.candidates[0].content && j.candidates[0].content.parts && j.candidates[0].content.parts[0] && j.candidates[0].content.parts[0].text;
  if (!text) throw new Error('Gemini returned no text');
  return text;
}
async function callOpenRouter(prompt, model, key) {
  const res = await fetch('https://openrouter.ai/api/v1/chat/completions', {
    method: 'POST', headers: { 'Authorization': 'Bearer ' + key, 'Content-Type': 'application/json' },
    body: JSON.stringify({ model, messages: [{ role: 'user', content: prompt }] }),
  });
  if (!res.ok) throw new Error('OpenRouter HTTP ' + res.status + ': ' + (await res.text()).slice(0, 200));
  const j = await res.json();
  const text = j && j.choices && j.choices[0] && j.choices[0].message && j.choices[0].message.content;
  if (!text) throw new Error('OpenRouter returned no text');
  return text;
}
function parseAiJson(text) {
  let t = String(text || '').trim();
  t = t.replace(/^```(?:json)?\s*/i, '').replace(/```\s*$/, '').trim();
  const start = t.indexOf('{');
  const end = t.lastIndexOf('}');
  if (start >= 0 && end > start) t = t.slice(start, end + 1);
  try { return JSON.parse(t); } catch (_) { throw new Error('AI reply was not valid JSON.'); }
}

async function main() {
  const cfg = loadConfig();
  const inboxPrefix = cfg.inboxPrefix || 'inbox/';
  const bucket = (process.env.R2_BUCKET || '').trim();
  const account = (process.env.R2_ACCOUNT_ID || '').trim();
  const accessKey = (process.env.R2_ACCESS_KEY_ID || '').trim();
  const secretKey = (process.env.R2_SECRET_ACCESS_KEY || '').trim();
  const endpoint = (process.env.R2_ENDPOINT || (account ? 'https://' + account + '.r2.cloudflarestorage.com' : '')).replace(/\/+$/, '');
  const ghToken = (process.env.GITHUB_TOKEN || '').trim();

  log('Kinetix R2 inbox auto-release' + (DRY_RUN ? ' [DRY RUN]' : ''));
  log('Repo: ' + cfg.owner + '/' + cfg.repo + '@' + cfg.branch + ' · catalog: ' + cfg.catalogPath);
  log('Public URL base: ' + cfg.publicBaseUrl);

  const missing = [];
  if (!bucket) missing.push('R2_BUCKET');
  if (!endpoint) missing.push('R2_ACCOUNT_ID (or R2_ENDPOINT)');
  if (!accessKey) missing.push('R2_ACCESS_KEY_ID');
  if (!secretKey) missing.push('R2_SECRET_ACCESS_KEY');
  if (!ghToken) missing.push('GITHUB_TOKEN');
  if (missing.length) {
    log('Missing settings: ' + missing.join(', '));
    if (!DRY_RUN) { writeSummary(); process.exit(1); }
  }

  const s3 = new S3Client({
    region: 'auto',
    endpoint: endpoint || 'http://127.0.0.1:9',
    forcePathStyle: true,
    credentials: { accessKeyId: accessKey || 'dry', secretAccessKey: secretKey || 'dry' },
    requestChecksumCalculation: 'WHEN_REQUIRED',
    responseChecksumValidation: 'WHEN_REQUIRED',
  });
  const gh = makeGitHub(cfg);

  // 0. Optional: ingest an APK and/or its sidecar JSON from public URLs into inbox/.
  let ingestedApkKey = null;
  if (INGEST_URL) {
    log('Ingest URL: ' + INGEST_URL);
    if (!/^https?:\/\//i.test(INGEST_URL)) { throw new Error('INGEST_URL must start with http:// or https://'); }
    let urlObj;
    try { urlObj = new URL(INGEST_URL); } catch (_) { throw new Error('INGEST_URL is not a valid URL'); }
    let fileName = decodeURIComponent(urlObj.pathname.split('/').pop() || '').trim();
    if (!fileName) fileName = 'ingest.apk';
    if (!/\.apk$/i.test(fileName)) fileName = fileName + '.apk';
    fileName = fileName.replace(/[^A-Za-z0-9._-]+/g, '-').replace(/-+/g, '-');
    const inboxKey = inboxPrefix + fileName;
    if (DRY_RUN) {
      log('  [dry] would download ' + INGEST_URL + ' → ' + inboxKey);
    } else {
      log('  downloading ' + INGEST_URL + ' …');
      const res = await fetch(INGEST_URL, { redirect: 'follow' });
      if (!res.ok) throw new Error('download failed: HTTP ' + res.status);
      const ab = await res.arrayBuffer();
      const bytes = Buffer.from(ab);
      if (!bytes.length) throw new Error('downloaded file is empty');
      if (bytes.length > MAX_APK_MB * 1024 * 1024) throw new Error('file is ' + formatSize(bytes.length) + ', over the ' + MAX_APK_MB + ' MB limit');
      await s3.send(new PutObjectCommand({
        Bucket: bucket, Key: inboxKey, Body: bytes,
        ContentType: 'application/vnd.android.package-archive',
        CacheControl: 'public, max-age=31536000',
      }));
      log('  saved ' + inboxKey + ' (' + formatSize(bytes.length) + ')');
      ingestedApkKey = inboxKey;
    }
  }

  if (SIDECAR_URL) {
    log('Sidecar URL: ' + SIDECAR_URL);
    if (!/^https?:\/\//i.test(SIDECAR_URL)) throw new Error('SIDECAR_URL must start with http:// or https://');
    let u;
    try { u = new URL(SIDECAR_URL); } catch (_) { throw new Error('SIDECAR_URL is not a valid URL'); }
    let targetKey = null;
    if (ingestedApkKey) targetKey = sidecarKeyFor(ingestedApkKey);
    else {
      let fileName = decodeURIComponent(u.pathname.split('/').pop() || '').trim();
      if (!fileName) fileName = 'sidecar.json';
      if (!/\.json$/i.test(fileName)) fileName = fileName + '.json';
      fileName = fileName.replace(/[^A-Za-z0-9._-]+/g, '-').replace(/-+/g, '-');
      targetKey = inboxPrefix + fileName;
    }
    if (DRY_RUN) {
      log('  [dry] would download ' + SIDECAR_URL + ' → ' + targetKey);
    } else {
      log('  downloading ' + SIDECAR_URL + ' …');
      const res = await fetch(SIDECAR_URL, { redirect: 'follow' });
      if (!res.ok) throw new Error('sidecar download failed: HTTP ' + res.status);
      const text = await res.text();
      try { JSON.parse(text); } catch (_) { throw new Error('sidecar is not valid JSON'); }
      const bytes = Buffer.from(text, 'utf8');
      await s3.send(new PutObjectCommand({
        Bucket: bucket, Key: targetKey, Body: bytes,
        ContentType: 'application/json',
        CacheControl: 'public, max-age=31536000',
      }));
      log('  saved ' + targetKey + ' (' + formatSize(bytes.length) + ')');
    }
  }

  // 1. List inbox/
  const objects = [];
  let token;
  do {
    const out = await s3.send(new ListObjectsV2Command({ Bucket: bucket, Prefix: inboxPrefix, ContinuationToken: token }));
    for (const o of out.Contents || []) if (o.Key && o.Key !== inboxPrefix && !o.Key.endsWith('/')) objects.push(o);
    token = out.IsTruncated ? out.NextContinuationToken : undefined;
  } while (token);
  const keys = objects.map(o => o.Key);
  const sizeByKey = new Map(objects.map(o => [o.Key, o.Size || 0]));
  log('Inbox objects: ' + keys.length);

  const apkKeys = keys.filter(k => /\.apk$/i.test(k)).sort();
  if (!apkKeys.length) { log('No .apk files in ' + inboxPrefix + ' — nothing to publish.'); writeSummary(); return; }

  async function getInboxBytes(key) {
    const res = await s3.send(new GetObjectCommand({ Bucket: bucket, Key: key }));
    return streamToBytes(res.Body);
  }
  async function putObject(key, bytes, cacheControl) {
    if (DRY_RUN) { log('  [dry] put ' + key + ' (' + formatSize(bytes.length) + ')'); return; }
    await s3.send(new PutObjectCommand({
      Bucket: bucket, Key: key, Body: bytes, ContentType: contentTypeFor(key),
      CacheControl: cacheControl || 'public, max-age=31536000',
    }));
    log('  put ' + key + ' (' + formatSize(bytes.length) + ')');
  }
  async function readSidecar(apkKey) {
    const sk = sidecarKeyFor(apkKey);
    if (!keys.includes(sk)) return {};
    try {
      const bytes = await getInboxBytes(sk);
      const j = JSON.parse(bytes.toString('utf8'));
      return j && typeof j === 'object' ? j : {};
    } catch (e) {
      log('  sidecar ' + sk + ' is not valid JSON: ' + e.message);
      return {};
    }
  }

  const usedKeys = new Set();
  const pending = []; // { app, apkKey, assetPuts:[{key,bytes}], cleanupKeys:[] }
  let catalog = null;
  let catalogSha = null;

  for (const apkKey of apkKeys) {
    log('\nAPK: ' + apkKey);
    try {
      const declaredSize = sizeByKey.get(apkKey) || 0;
      if (declaredSize > MAX_APK_MB * 1024 * 1024) {
        log('  skip: ' + formatSize(declaredSize) + ' is larger than the ' + MAX_APK_MB + ' MB limit (MAX_APK_MB).');
        continue;
      }
      const sidecar = await readSidecar(apkKey);
      // Normalize field names used by monkey-dl sidecars (iconUrl/bannerUrl/versionName/etc.).
      if (!sidecar.icon && sidecar.iconUrl) sidecar.icon = sidecar.iconUrl;
      if (!sidecar.banner && sidecar.bannerUrl) sidecar.banner = sidecar.bannerUrl;
      if (!sidecar.version && sidecar.versionName) sidecar.version = sidecar.versionName;
      const hadDesc = !!String(sidecar.description || '').trim();
      const hadFeatures = (Array.isArray(sidecar.modFeatures) && sidecar.modFeatures.length) ||
        (typeof sidecar.modFeatures === 'string' && sidecar.modFeatures.trim());
      const hadChangelog = !!String(sidecar.changelog || sidecar.releaseNotes || sidecar.notes || '').trim();
      const hadShots = Array.isArray(sidecar.screenshots) ? sidecar.screenshots.length :
        (typeof sidecar.screenshots === 'string' && sidecar.screenshots.trim());
      const hadBanner = !!String(sidecar.banner || sidecar.bannerUrl || '').trim();
      const hadIcon = !!String(sidecar.icon || sidecar.iconUrl || '').trim();
      const bytes = await getInboxBytes(apkKey);
      if (!bytes.length) { log('  skip: empty file.'); continue; }
      const isZip = bytes.length >= 4 && bytes[0] === 0x50 && bytes[1] === 0x4b && bytes[2] === 0x03 && bytes[3] === 0x04;
      if (!isZip) {
        const head = bytes.subarray(0, 64).toString('utf8').replace(/\s+/g, ' ').trim();
        log('  skip: NOT a real APK/ZIP (' + formatSize(bytes.length) + ', starts with: "' + head + '") — scraper uploaded an HTML/error page.');
        continue;
      }
      const bundle = await parseApkBundle(new Uint8Array(bytes));
      const meta = bundle.meta || {};
      const detected = detectCategory(meta, apkKey, bundle.gameEngine);

      const name = String(sidecar.name || meta.label || baseName(apkKey) || 'Android App').trim();
      let packageName = String(sidecar.packageName || sidecar.package || sidecar.appId || meta.packageName || '').trim();
      if (!packageName) {
        const cleanQuery = name
          .replace(/\b(download|free|on|android|mod|apk|v?\d+(?:\.\d+)+|unlimited|money|diamonds|premium|unlocked|menu|choices|coins|gems|tickets|attack|god|mode|one|hit|all)\b/gi, ' ')
          .replace(/[()[\]{}+,-]+/g, ' ')
          .replace(/\s+/g, ' ')
          .trim();
        if (cleanQuery.length >= 2) {
          try {
            const hits = await gplay.search({ term: cleanQuery, num: 1, lang: 'en', country: 'us' });
            if (hits && hits[0] && hits[0].appId) {
              packageName = String(hits[0].appId).trim();
              log('  Play Search resolved package: ' + packageName + ' (from "' + cleanQuery + '")');
            }
          } catch (e) {
            log('  Play Search failed: ' + e.message);
          }
        }
      }
      if (!packageName) { log('  skip: no package name found in APK (' + formatSize(bytes.length) + '), sidecar, or Play Search.'); continue; }
      const version = String(sidecar.version || sidecar.versionName || meta.versionName || (baseName(apkKey).match(/v?(\d+(?:\.\d+)+)/i) || [])[1] || '1.0').trim();
      const versionCode = Number.isFinite(Number(sidecar.versionCode)) && Number(sidecar.versionCode) > 0
        ? Number(sidecar.versionCode) : (Number(meta.versionCode) || 0);
      let minSdk = Number(sidecar.minSdk ?? sidecar.minAndroid ?? sidecar.supportedAndroid ?? meta.minSdk ?? 0) || 0;

      // Auto-fetch public store listing (icon, screenshots, banner, description, Android version) from Google Play.
      const play = packageName ? await fetchPlayMeta(packageName) : null;
      let playDescription = '';
      if (play) {
        log('  Play Store: ' + play.title + ' · ' + play.screenshots.length + ' screenshots' + (play.banner ? ' · banner' : ''));
        if (!hadIcon && play.icon) sidecar.icon = play.icon;
        if (!hadBanner && play.banner) sidecar.banner = play.banner;
        if (!hadShots && play.screenshots.length) sidecar.screenshots = play.screenshots.slice(0, 8);
        if (!hadDesc && play.description) playDescription = play.description;
        if (!minSdk && play.androidVersion) minSdk = androidVersionToMinSdk(play.androidVersion);
      }

      // Derive mod features from the file name when none are provided (best-effort).
      if (!(Array.isArray(sidecar.modFeatures) && sidecar.modFeatures.length) &&
          !(typeof sidecar.modFeatures === 'string' && sidecar.modFeatures.trim())) {
        const lower = (apkKey + ' ' + name).toLowerCase();
        const derived = [];
        if (/mod\s*menu/.test(lower)) derived.push('Mod Menu');
        if (/unlimited\s*(money|coins|cash|gems|gold)/.test(lower)) derived.push('Unlimited Money');
        if (/unlimited\s*(ammo|bullets|health|hp)/.test(lower)) derived.push('Unlimited Ammo');
        if (/unlock(ed)?\s*(all|vehicles|cars|levels|skins)/.test(lower)) derived.push('Unlocked All');
        if (/no\s*ads/.test(lower)) derived.push('No Ads');
        if (/god\s*mode/.test(lower)) derived.push('God Mode');
        if (/premium/.test(lower)) derived.push('Premium Unlocked');
        if (derived.length) sidecar.modFeatures = derived;
        else if (/mod/i.test(lower)) sidecar.modFeatures = ['Modded'];
      }

      // Default changelog/description if still empty (after AI attempt below).

      const category = CATEGORIES.includes(sidecar.category) ? sidecar.category : detected.category;

      // Optional AI auto-fill for missing text fields (needs GEMINI_API_KEY or OPENROUTER_API_KEY secret).
      const needDesc = !hadDesc && !playDescription;
      const needFeatures = !hadFeatures;
      const needChangelog = !hadChangelog;
      const hasKey = (AI_PROVIDER === 'openrouter' && OPENROUTER_API_KEY) ||
        (AI_PROVIDER !== 'openrouter' && GEMINI_API_KEY);
      if ((needDesc || needFeatures || needChangelog) && hasKey) {
        try {
          const prompt = 'You are filling metadata for an Android app release in a mod store.\n' +
            'App name: ' + name + '\nPackage: ' + packageName + '\nVersion: ' + version + '\n' +
            'Category: ' + category + '\nMin Android API level: ' + minSdk + '\n\n' +
            'Return ONLY a JSON object with these fields (no markdown, no extra text):\n' +
            '{"description": "1-2 sentences about the app", ' +
            '"modFeatures": ["3-6 short mod feature strings"], ' +
            '"changelog": "short release notes"}';
          const text = AI_PROVIDER === 'openrouter'
            ? await callOpenRouter(prompt, OPENROUTER_MODEL, OPENROUTER_API_KEY)
            : await callGemini(prompt, GEMINI_MODEL, GEMINI_API_KEY);
          const parsed = parseAiJson(text);
          if (needDesc && parsed.description) sidecar.description = String(parsed.description).trim();
          if (needFeatures && (Array.isArray(parsed.modFeatures) || Array.isArray(parsed.features))) {
            sidecar.modFeatures = (parsed.modFeatures || parsed.features).map(s => String(s).trim()).filter(Boolean);
          }
          if (needChangelog && (parsed.changelog || parsed.releaseNotes || parsed.notes)) {
            sidecar.changelog = String(parsed.changelog || parsed.releaseNotes || parsed.notes).trim();
          }
          log('  AI auto-filled: ' + [needDesc && 'description', needFeatures && 'modFeatures', needChangelog && 'changelog'].filter(Boolean).join(', '));
        } catch (e) {
          log('  AI auto-fill skipped: ' + e.message);
        }
      }
      const now = new Date().toISOString();

      // Load the catalog once, after the first APK parsed fine.
      if (!catalog) {
        const cur = await gh.readCatalog();
        catalog = cur.data;
        catalogSha = cur.sha;
      }
      const existingIdx = catalog.apps.findIndex(a => String(a.packageName || '').toLowerCase() === packageName.toLowerCase());
      const existing = existingIdx >= 0 ? catalog.apps[existingIdx] : null;
      const id = existing && existing.id ? existing.id : (sidecar.id ? slugify(sidecar.id)
        : uniqueId(slugify(name), catalog.apps));

      log('  name: ' + name + ' · package: ' + packageName + ' · version: ' + version + ' (' + versionCode + ')');
      log('  category: ' + category + ' · ' + formatSize(bytes.length) + ' · ' + (existing ? 'updating ' + existing.id : 'new release ' + id));

      const assetPuts = [];
      const cleanup = [apkKey, sidecarKeyFor(apkKey)];
      // APK
      const apkObjectKey = 'apks/' + id + '.apk';
      assetPuts.push({ key: apkObjectKey, bytes, cache: 'public, max-age=604800' });

      // Icon: sidecar.icon (URL or inbox key) > APK icon
      let iconUrl = '';
      const iconSpec = sidecar.icon;
      if (isHttp(iconSpec)) iconUrl = String(iconSpec).trim();
      else if (iconSpec) {
        const ik = resolveInboxAttachment(iconSpec, inboxPrefix);
        if (keys.includes(ik)) {
          const ib = await getInboxBytes(ik);
          const ext = extOf(ik, 'png');
          const iconKey = 'icons/' + id + '.' + ext;
          assetPuts.push({ key: iconKey, bytes: ib });
          cleanup.push(ik);
          iconUrl = publicUrl(cfg.publicBaseUrl, iconKey);
        } else log('  warn: sidecar icon ' + ik + ' is not in ' + inboxPrefix);
      }
      if (!iconUrl && bundle.icon && bundle.icon.bytes && bundle.icon.bytes.length) {
        const iconKey = 'icons/' + id + '.' + (bundle.icon.ext || 'png');
        assetPuts.push({ key: iconKey, bytes: Buffer.from(bundle.icon.bytes) });
        iconUrl = publicUrl(cfg.publicBaseUrl, iconKey);
        log('  icon from APK: ' + bundle.icon.name);
      }

      // Banner
      let bannerUrl = '';
      if (isHttp(sidecar.banner)) bannerUrl = String(sidecar.banner).trim();
      else if (sidecar.banner) {
        const bk = resolveInboxAttachment(sidecar.banner, inboxPrefix);
        if (keys.includes(bk)) {
          const bb = await getInboxBytes(bk);
          const bannerKey = 'banners/' + id + '.' + extOf(bk, 'png');
          assetPuts.push({ key: bannerKey, bytes: bb });
          cleanup.push(bk);
          bannerUrl = publicUrl(cfg.publicBaseUrl, bannerKey);
        } else log('  warn: sidecar banner ' + bk + ' is not in ' + inboxPrefix);
      }

      // Screenshots: URLs stay as-is; inbox keys upload to screenshots/<id>-<n>.<ext>
      const screenshots = [];
      const rawShots = Array.isArray(sidecar.screenshots) ? sidecar.screenshots
        : (typeof sidecar.screenshots === 'string' ? sidecar.screenshots.split(/[\r\n,]+/) : []);
      let shotNo = 1;
      for (const raw of rawShots) {
        const s = String(raw || '').trim();
        if (!s) continue;
        if (isHttp(s)) { screenshots.push(s); continue; }
        const sk = resolveInboxAttachment(s, inboxPrefix);
        if (!keys.includes(sk)) { log('  warn: screenshot ' + sk + ' is not in ' + inboxPrefix); continue; }
        const sb = await getInboxBytes(sk);
        const shotKey = 'screenshots/' + id + '-' + shotNo + '.' + extOf(sk, 'png');
        assetPuts.push({ key: shotKey, bytes: sb });
        cleanup.push(sk);
        screenshots.push(publicUrl(cfg.publicBaseUrl, shotKey));
        shotNo++;
      }

      if (!String(sidecar.description || '').trim() && playDescription) sidecar.description = playDescription;
      if (!String(sidecar.description || '').trim()) sidecar.description = name + ' modded build v' + version + '.';
      if (!String(sidecar.changelog || sidecar.releaseNotes || '').trim()) sidecar.changelog = 'Modded build v' + version + '.';

      const modFeatures = Array.isArray(sidecar.modFeatures) ? sidecar.modFeatures.map(s => String(s).trim()).filter(Boolean)
        : (typeof sidecar.modFeatures === 'string' ? sidecar.modFeatures.split(',').map(s => s.trim()).filter(Boolean) : []);

      const incoming = {
        id,
        name,
        packageName,
        version,
        versionCode,
        minSdk,
        size: formatSize(bytes.length),
        category,
        iconUrl,
        bannerUrl,
        apkUrl: publicUrl(cfg.publicBaseUrl, apkObjectKey),
        sourceBadge: String(sidecar.source || sidecar.sourceBadge || (existing && existing.sourceBadge) || cfg.defaults.sourceBadge || 'Modded Build').trim(),
        modFeatures,
        changelog: String(sidecar.changelog || sidecar.releaseNotes || sidecar.notes || (existing && existing.changelog) || '').trim(),
        updatedAt: now,
        description: String(sidecar.description || (existing && existing.description) || '').trim(),
        author: String(sidecar.credit || sidecar.author || (existing && existing.author) || cfg.defaults.author || 'Aryan Raut').trim(),
        screenshots,
        platform: 'Android',
      };
      const app = upsertApp(catalog.apps, incoming, existing);
      if (existingIdx >= 0) catalog.apps[existingIdx] = app; else catalog.apps.unshift(app);

      // Stream-publish EACH release immediately (low RAM, instant visibility, one bad APK never blocks the rest).
      if (DRY_RUN) {
        log('  [dry] would publish: ' + app.id + ' · ' + app.name + ' · ' + app.version);
      } else {
        for (const a of assetPuts) await putObject(a.key, a.bytes, a.cache);
        const msg = 'chore(catalog): auto-release ' + app.name + ' ' + app.version;
        try {
          const out = await gh.writeCatalog(catalog.apps, catalogSha, msg);
          catalogSha = (out && out.content && out.content.sha) || catalogSha;
        } catch (e) {
          if (e.status === 409 || e.status === 422) {
            log('  catalog changed concurrently — re-reading & merging…');
            const fresh = await gh.readCatalog();
            const i = fresh.data.apps.findIndex(x => x.id === app.id ||
              String(x.packageName || '').toLowerCase() === String(app.packageName || '').toLowerCase());
            const merged = i >= 0 ? upsertApp(fresh.data.apps, app, fresh.data.apps[i]) : app;
            if (i >= 0) fresh.data.apps[i] = merged; else fresh.data.apps.unshift(merged);
            const out = await gh.writeCatalog(fresh.data.apps, fresh.sha, msg);
            catalog = fresh.data;
            catalogSha = (out && out.content && out.content.sha) || fresh.sha;
          } else throw e;
        }
        const del = cleanup.filter(k => keys.includes(k));
        if (del.length) {
          await s3.send(new DeleteObjectsCommand({
            Bucket: bucket,
            Delete: { Objects: del.map(k => ({ Key: k })), Quiet: true },
          }));
        }
        log('  LIVE in catalog.json: ' + app.name + ' ' + app.version);
      }

      pending.push({ app, apkKey, assetPuts: [], cleanup, isNew: !existing });
      cleanup.forEach(k => usedKeys.add(k));
    } catch (e) {
      log('  ERROR on ' + apkKey + ': ' + e.message + ' (left in inbox for the next run)');
    }
  }

  if (!pending.length) { log('\nNothing to publish.'); writeSummary(); return; }

  log('\nDone. Published ' + pending.length + ' release(s) live.');
  writeSummary();
}

/** Turns "shot1.png" or "inbox/shot1.png" into an inbox object key. */
function resolveInboxAttachment(spec, inboxPrefix) {
  let s = String(spec || '').trim().replace(/\\/g, '/').replace(/^\.\//, '').replace(/^\/+/, '');
  if (s.startsWith(inboxPrefix)) return s;
  return inboxPrefix + s;
}

main().catch(async (e) => {
  log('\nFAILED: ' + (e && e.message ? e.message : String(e)));
  if (e && e.name === 'CredentialsProviderError') log('Check the R2 secrets: R2_ACCOUNT_ID, R2_ACCESS_KEY_ID, R2_SECRET_ACCESS_KEY, R2_BUCKET.');
  if (e && /getaddrinfo|ENOTFOUND|ECONNREFUSED|fetch failed/i.test(String(e.message))) log('Network or endpoint error. Check R2_ACCOUNT_ID / R2_ENDPOINT and that the bucket exists.');
  writeSummary();
  process.exit(1);
});
