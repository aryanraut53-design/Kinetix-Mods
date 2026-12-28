# Kinetix Mods — R2 inbox auto-release

Automates the release steps after you have a mod APK: parse the APK, upload the APK, icon,
banner and screenshots to your Cloudflare R2 bucket, add or update the release in
`catalog.json` on GitHub, and remove the processed files from the R2 inbox.

The free store (`index.html` and the Android app) reads `catalog.json`, so every release
goes live without using the Admin Panel.

> This pipeline does **not** download APKs from an1.com, liteapks.com, apkvision.org or
> other mod sites. You add the APK files yourself (from your own builds or from sources
> that allow redistribution). The pipeline only handles the upload and catalog work.
>
> For everything else it auto-fetches from the public Google Play listing by package name:
> icon, screenshots, banner (header image), description and the minimum Android version.
> Mod-specific details (mod features, changelog) come from the sidecar JSON or, if you add
> a `GEMINI_API_KEY` / `OPENROUTER_API_KEY` secret, from AI. If Play has no listing (for
> example a package not published on Play), those fields stay empty unless a sidecar fills them.

## How it works

1. A GitHub Actions workflow (`.github/workflows/r2-auto-release.yml`) runs every 30 minutes
   and on manual start.
2. It lists `inbox/` in your R2 bucket and takes every `*.apk` file.
3. For each APK it reads the package name, app name, version, version code, icon and
   category from the APK itself (`automation/apk_meta.mjs`).
4. It uploads to R2:
   - `apks/<id>.apk`
   - `icons/<id>.<png|webp>`
   - `screenshots/<id>-1.png`, `screenshots/<id>-2.png`, …
   - `banners/<id>.<ext>`
5. It adds or updates the release in `catalog.json` on GitHub (matched by package name;
   the existing `id` is kept). File URLs use `publicBaseUrl` + `/` + object key.
6. Only after the catalog commit succeeds, the processed inbox objects are deleted.

If anything fails for one APK, that file stays in `inbox/` and the next run tries again.

## One-time setup

### 1. Cloudflare R2 bucket

1. Cloudflare dashboard → **R2** → create a bucket (for example `kinetix-mods`).
2. Bucket → **Settings** → **Public access** → enable the **r2.dev** subdomain (or connect a
   custom domain).
3. Copy the public URL (like `https://pub-xxxx.r2.dev`). If it is different from the one in
   `automation/config.json`, update `publicBaseUrl`.
4. Bucket → **Settings** → **CORS policy** (optional, needed only if a browser uploads to
   the bucket):

   ```json
   [
     {
       "AllowedOrigins": ["*"],
       "AllowedMethods": ["GET", "PUT", "HEAD"],
       "AllowedHeaders": ["*"]
     }
   ]
   ```

   The GitHub Action uses the S3 API, so it does not need CORS.
5. Create an **R2 API token** (R2 → Manage R2 API Tokens) with **Object Read & Write**
   permission, limited to this bucket. Note the **Access Key ID**, **Secret Access Key** and
   your **Account ID**.

### 2. GitHub secrets

Repository → **Settings** → **Secrets and variables** → **Actions** → **New repository secret**:

| Secret | Value |
| --- | --- |
| `R2_ACCOUNT_ID` | Cloudflare account ID (R2 overview page) |
| `R2_ACCESS_KEY_ID` | R2 API token Access Key ID |
| `R2_SECRET_ACCESS_KEY` | R2 API token Secret Access Key |
| `R2_BUCKET` | Bucket name, for example `kinetix-mods` |

`GITHUB_TOKEN` is provided by GitHub automatically; the workflow has `contents: write` so it
can commit `catalog.json`.

### 3. Publish the automation

Commit and push this folder (`automation/`) and `.github/workflows/r2-auto-release.yml` to
the `Kinetix-Mods` repository. In **Actions**, open **R2 inbox auto-release** and press
**Run workflow** with `dry_run` checked first to see the plan without writes.

## Adding a mod

1. Upload `MyMod.apk` into the `inbox/` folder of the R2 bucket (R2 dashboard → Objects →
   Upload, or `aws s3 cp MyMod.apk s3://<bucket>/inbox/ --endpoint-url https://<ACCOUNT_ID>.r2.cloudflarestorage.com`).
   Or start the workflow manually with `ingest_url` set to a public APK link; it will be
   downloaded into `inbox/` first. Add `sidecar_url` to download the matching sidecar JSON
   (screenshots, banner, mod features, release notes, description, minSdk) in the same run.
2. Optional: add `MyMod.json` next to it for extra details. Optional: upload screenshots
   and a banner into `inbox/` too.
3. Wait for the next run (≤ 30 minutes), or start the workflow manually, or run locally
   (see below). The release appears in the store after the catalog commit.

## Optional sidecar `inbox/<same-name>.json`

```json
{
  "name": "Earn To Die 2 Mod Menu",
  "packageName": "com.notdoppler.earntodie2",
  "version": "1.4.12",
  "versionCode": 10412,
  "minSdk": 21,
  "category": "Games",
  "sourceBadge": "Modded Build",
  "author": "Aryan Raut",
  "modFeatures": ["Mod Menu", "Unlimited Money", "No Ads"],
  "changelog": "Fixed crash on Android 15 and added new car.",
  "description": "Drive through zombies and upgrade your car.",
  "screenshots": ["shot1.png", "shot2.png", "https://example.com/direct-shot.png"],
  "banner": "banner.png",
  "icon": "custom-icon.png"
}
```

Rules:

- Every field is optional. Missing fields come from the APK or from `defaults` in
  `automation/config.json`.
- `category` must be `Games`, `Tools`, `Entertainment` or `Widgets`.
- `screenshots`, `banner` and `icon` can be direct `https://` URLs or file names inside
  `inbox/` (for example `shot1.png` means `inbox/shot1.png`).
- `modFeatures` can be an array or a comma-separated string.
- `minSdk` is the minimum Android API level (for example `21` = Android 5.0). It is read from
  the APK automatically when not given.
- When the package name already exists in `catalog.json`, the release is updated in place
  and the existing `id` is kept. Fields you do not give (description, banner, screenshots,
  features, changelog) keep their old values from the catalog.

## Run locally

```bash
cd automation
npm install
export R2_ACCOUNT_ID=...
export R2_ACCESS_KEY_ID=...
export R2_SECRET_ACCESS_KEY=...
export R2_BUCKET=...
export GITHUB_TOKEN=...        # token with Contents: Read and write
DRY_RUN=1 node run.mjs         # plan only
node run.mjs                   # real run
```

Optional environment variables: `DRY_RUN`, `MAX_APK_MB` (default 250), `PUBLIC_BASE_URL`,
`CATALOG_PATH`, `INBOX_PREFIX`, `GITHUB_REPOSITORY` (`owner/repo`), `R2_ENDPOINT`,
`GITHUB_API_BASE`.

## Limits and notes

- Files larger than `MAX_APK_MB` are skipped and left in the inbox.
- GitHub accepts the catalog commit through the Contents API. Keep `catalog.json` under
  1 MB (roughly several thousand releases). R2 has no such limit for the APKs.
- Icon size: the icon is taken from the APK (largest density, adaptive icons supported) or
  from `icon` in the sidecar.
