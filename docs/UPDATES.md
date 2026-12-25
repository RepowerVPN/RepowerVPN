# In-app update releases

Builds 1.4–1.8 already include the native updater behind the WebView settings page. In 1.9.0 (`versionCode` 190) the Compose settings screen calls the same `DeltaUpdateManager` directly: **Check for updates** fetches `updates/release-manifest.json`, shows whether a delta or full APK will be downloaded, displays progress, requests Android's unknown-sources permission when needed, and hands the verified APK to `PackageInstaller`.

The updater prefers the canonical `RepowerVPN/RepowerVPN` raw manifest, then the legacy `smartlmgpt-create/RepowerVPN` raw path, then the GitHub Releases API fallback. A delta is used only when BOTH the installed `versionCode` and the exact SHA-256 of the installed base APK match a manifest entry. The reconstructed APK is checked for package name, version code/name, SHA-256, and the installed app's signing certificate before installation. If no compatible delta exists, or delta download/apply fails, the verified full APK is downloaded instead.

Android installs complete APK packages, not changed files. Delta updates only reduce download size; the full APK is still reconstructed locally. The user must allow installs from Repower VPN and confirm Android's installation dialog.

## Publishing the 1.9.0 update

The files currently prepared for v1.9.0 live under `updates/releases/v1.9.0/`, with the aggregate manifest at `updates/release-manifest.json` and a copy at `updates/releases/v1.9.0/update-manifest.json`.

1. Build and sign the APK with the same certificate as the installed app:
   `pwsh -ExecutionPolicy Bypass -File .\scripts\Build-Repower-1.9.0-National.ps1 -SkipInstall`
2. Repack and re-sign the universal update target:
   `pwsh -ExecutionPolicy Bypass -File .\scripts\Build-Repower-1.9.0-UpdateApk.ps1`
   The script compresses native libraries while keeping `resources.arsc` STORED and `extractNativeLibs=true`, producing a signed `Repower-1.9.0-universal.apk` under GitHub's 100 MB raw-file limit (about 84 MB instead of 193 MB). This is what makes the full-APK fallback downloadable by old builds from `raw.githubusercontent.com` without redirects.
3. Generate the manifest and deltas for every exact installed base APK:
   `python scripts/build_release_manifest.py --target-apk updates/releases/v1.9.0/Repower-1.9.0-universal.apk --version-code 190 --version-name 1.9.0 --assets-dir updates/releases/v1.9.0 --output updates/release-manifest.json --asset-base-url https://raw.githubusercontent.com/smartlmgpt-create/RepowerVPN/main/updates/releases/v1.9.0 --tag v1.9.0 --base 140=path/to/exact-1.4.0.apk ...`
   Repeat `--base VERSION_CODE=PATH` for every known installed APK. Patches use exact installed-base hashes; large patches (>= 50% of the full APK by default) are omitted so those builds use the smaller compressed full APK.
4. Run `python scripts/test_delta_patch.py`, then apply each generated `.rpd` with `DeltaPatchSelfTest` and confirm the reconstructed APK's SHA-256 equals the manifest target hash. Verify the target's signature, package name, and version with `apksigner` and `aapt`.
5. Publish the target APK, every listed `.rpd`, and `update-manifest.json` under `updates/releases/v1.9.0/` on the `main` branch. The manifest's asset URLs intentionally use the legacy `smartlmgpt-create/RepowerVPN` raw path because 1.4–1.8 builds only trust that host/path and GitHub serves it without redirect. Also attach the same files plus `update-manifest.json` to the `v1.9.0` GitHub Release for the release-API fallback.

The generator omits a patch if it is not sufficiently smaller than the full APK or exceeds the updater's 128 MiB patch limit. The manifest contains expected SHA-256 values and sizes; the app rejects mismatched or oversized assets. Never alter published files afterwards: installed-base hashes bind each delta to an exact APK.

The APK delta updater and separate content-pack manager are available in this build. Users on older builds without those features need a one-time manual APK update. APK installs still require Android's install confirmation.

## Data-only content packs

The app checks `updates/content-packs/manifest.json` in this repository at most once per 24 hours. It shows the localized description, version, and download size before downloading anything. The user can accept or decline; only an accepted pack is downloaded and applied. A manual **Check language and appearance packs** button is also available.

Content packs update existing UI translation keys, a small allowlist of native tile/notification text, allowlisted theme colors, the built-in compact/comfortable layout choices, and supported feature switches. These switches can enable or disable only behavior already implemented in the APK; they cannot add functions or configure OAuth. Mozilla OAuth PKCE, secure token storage, login state, and the Android redirect handler are present, but sign-in remains disabled until an authorized RepowerVPN client, endpoints, scopes, and redirect are configured in a signed APK. See `docs/FENIX_AUTH.md`. Mozilla sign-in alone does not grant VPN access, a 50 GB quota, or server configuration. Packs are JSON data only: the app rejects unknown fields, unsupported colors/layouts, unsafe text, oversized files, mismatched sizes, and SHA-256 mismatches. No JavaScript, HTML, CSS, or other executable content is accepted. New executable behavior still requires a signed APK update.

To publish a pack, add `content-pack-N.json` under `updates/content-packs/` and regenerate the manifest:

```sh
python scripts/create_content_pack_manifest.py \
  --pack-file updates/content-packs/content-pack-2.json \
  --version 2 \
  --min-version-code 6 \
  --description-fa "توضیح کوتاه تغییرات" \
  --description-en "Short update description" \
  --description-ru "Краткое описание обновления"
```

Commit the pack and generated `manifest.json` to the `main` branch. Keep each versioned pack file available because the manifest hash binds the download to its exact contents. The current schema limits packs to 512 KiB and supports the existing `fa`, `en`, and `ru` interface languages.

---

# انتشار به‌روزرسانی درون‌برنامه‌ای

نسخه‌های ۱.۴ تا ۱.۸ از قبل به‌روزرسان بومی را در صفحهٔ تنظیمات WebView دارند. در نسخهٔ ۱.۹.۰ (`versionCode` 190) صفحهٔ تنظیمات Compose مستقیماً همان `DeltaUpdateManager` را صدا می‌زند: دکمهٔ **بررسی به‌روزرسانی** فایل `updates/release-manifest.json` را می‌گیرد، نشان می‌دهد دانلود دلتا است یا APK کامل، پیشرفت را نمایش می‌دهد، در صورت نیاز اجازهٔ نصب از منابع ناشناس را درخواست می‌کند و APK تأییدشده را به `PackageInstaller` اندروید می‌سپارد.

به‌روزرسان ابتدا Manifest خام مخزن `RepowerVPN/RepowerVPN`، سپس مسیر خام قدیمی `smartlmgpt-create/RepowerVPN` و در نهایت GitHub Releases API را بررسی می‌کند. دلتا فقط وقتی استفاده می‌شود که هم `versionCode` نصب‌شده و هم SHA-256 دقیق APK پایهٔ نصب‌شده با یک ورودی Manifest برابر باشد. APK بازسازی‌شده از نظر نام بسته، نسخه، SHA-256 و گواهی امضای هم‌سان با برنامهٔ نصب‌شده بررسی می‌شود و سپس نصب‌کنندهٔ اندروید باز می‌شود. اگر دلتای سازگار نباشد یا دانلود/اعمال دلتا شکست بخورد، APK کامل تأییدشده دانلود می‌شود.

اندروید بستهٔ کامل APK را نصب می‌کند، نه فایل‌های تغییرکرده را به‌تنهایی. delta فقط حجم انتقال شبکه را کم می‌کند و APK کامل در دستگاه بازسازی و نصب می‌شود. کاربر باید اجازهٔ نصب از Repower VPN را فعال کند و نصب را در اندروید تأیید کند.

## انتشار به‌روزرسانی ۱.۹.۰

فایل‌های آمادهٔ نسخهٔ ۱.۹.۰ در `updates/releases/v1.9.0/` قرار دارند؛ Manifest اصلی در `updates/release-manifest.json` و یک نسخه از آن در `updates/releases/v1.9.0/update-manifest.json` است.

۱. APK را با همان گواهی نسخهٔ نصب‌شده بسازید و امضا کنید:
   `pwsh -ExecutionPolicy Bypass -File .\scripts\Build-Repower-1.9.0-National.ps1 -SkipInstall`
۲. APK مقصد جهانی را دوباره بسته‌بندی و امضا کنید:
   `pwsh -ExecutionPolicy Bypass -File .\scripts\Build-Repower-1.9.0-UpdateApk.ps1`
   این اسکریپت کتابخانه‌های بومی را فشرده می‌کند، `resources.arsc` را STORED و `extractNativeLibs=true` را حفظ می‌کند و `Repower-1.9.0-universal.apk` امضاشده را زیر محدودیت ۱۰۰ مگابایتی فایل خام GitHub می‌سازد (حدود ۸۴ مگابایت به‌جای ۱۹۳ مگابایت). به همین دلیل نسخه‌های قدیمی می‌توانند جایگزین کامل را از `raw.githubusercontent.com` بدون تغییر مسیر دریافت کنند.
۳. Manifest و دلتاها را برای هر APK پایهٔ نصب‌شدهٔ دقیق بسازید:
   `python scripts/build_release_manifest.py --target-apk updates/releases/v1.9.0/Repower-1.9.0-universal.apk --version-code 190 --version-name 1.9.0 --assets-dir updates/releases/v1.9.0 --output updates/release-manifest.json --asset-base-url https://raw.githubusercontent.com/smartlmgpt-create/RepowerVPN/main/updates/releases/v1.9.0 --tag v1.9.0 --base 140=path/to/exact-1.4.0.apk ...`
   دستور `--base VERSION_CODE=PATH` را برای هر APK نصب‌شدهٔ شناخته‌شده تکرار کنید. دلتاها به SHA-256 دقیق APK پایه وابسته‌اند؛ دلتاهای بزرگ (به‌طور پیش‌فرض ۵۰٪ یا بیشتر از APK کامل) حذف می‌شوند تا آن دستگاه‌ها از APK کامل فشردهٔ کوچک‌تر استفاده کنند.
۴. `python scripts/test_delta_patch.py` را اجرا کنید، سپس هر `.rpd` ساخته‌شده را با `DeltaPatchSelfTest` اعمال کنید و مطمئن شوید SHA-256 APK بازسازی‌شده با SHA-256 هدف در Manifest برابر است. امضا، نام بسته و نسخهٔ مقصد را با `apksigner` و `aapt` بررسی کنید.
۵. APK مقصد، همهٔ فایل‌های `.rpd` فهرست‌شده و `update-manifest.json` را در مسیر `updates/releases/v1.9.0/` روی شاخهٔ `main` منتشر کنید. نشانی فایل‌های Manifest عمداً از مسیر خام قدیمی `smartlmgpt-create/RepowerVPN` استفاده می‌کند، چون نسخه‌های ۱.۴ تا ۱.۸ فقط همان میزبان/مسیر را معتبر می‌دانند و GitHub آن را بدون تغییر مسیر سرو می‌کند. همین فایل‌ها و `update-manifest.json` را برای جایگزین API انتشار به GitHub Release نسخهٔ `v1.9.0` هم پیوست کنید.

اگر delta به‌اندازهٔ کافی از APK کامل کوچک‌تر نباشد یا از سقف ۱۲۸ مگابایتی به‌روزرسان بیشتر باشد، سازنده آن را از Manifest حذف می‌کند. Manifest شامل SHA-256 و اندازهٔ موردانتظار فایل‌هاست و برنامه فایل‌های نامعتبر یا بیش‌ازحد بزرگ را نمی‌پذیرد. پس از انتشار، فایل‌های Release را تغییر ندهید؛ SHA-256 پایه، هر delta را به APK دقیق نصب‌شده پیوند می‌دهد.

به‌روزرسان و مدیر بسته‌های محتوای جداگانه در این بیلد موجودند. کاربران نسخه‌های قدیمی‌تر که این قابلیت‌ها را ندارند باید یک بار APK را دستی به‌روزرسانی کنند. نصب همچنان به تأیید اندروید نیاز دارد.

## بسته‌های محتوای داده‌ای

برنامه حداکثر هر ۲۴ ساعت Manifest مسیر `updates/content-packs/manifest.json` را در همین مخزن بررسی می‌کند. پیش از دریافت، توضیح محلی‌شده، نسخه و حجم به کاربر نشان داده می‌شود. کاربر می‌تواند به‌روزرسانی را بپذیرد یا رد کند؛ فقط پس از پذیرش، بسته دریافت و اعمال می‌شود. دکمهٔ **بررسی بسته‌های زبان و ظاهر** نیز برای بررسی دستی وجود دارد.

بسته‌ها کلیدهای ترجمهٔ موجود در رابط، تعدادی متن ثابت tile/اعلان، رنگ‌های مجاز تم، چیدمان‌های فشرده/راحتِ ازپیش‌پیاده‌سازی‌شده و فلگ‌های پشتیبانی‌شده را تغییر می‌دهند؛ بسته نمی‌تواند OAuth را پیکربندی یا فعال کند. زیرساخت PKCE، نگهداری امن توکن، وضعیت ورود و callback اندروید در APK وجود دارد، اما تا دریافت client، endpoint، scope و redirect مجاز برای RepowerVPN ورود غیرفعال است. جزئیات در `docs/FENIX_AUTH.md` است. ورود Mozilla به‌تنهایی دسترسی VPN، سهمیهٔ ۵۰ گیگابایت یا کانفیگ سرور نمی‌دهد. بسته JSON داده‌ای است: فیلد ناشناخته، رنگ یا چیدمان پشتیبانی‌نشده، متن ناامن، فایل بزرگ‌تر از حد، اندازهٔ نادرست و SHA-256 نامطابق رد می‌شود. JavaScript، HTML، CSS یا کد اجرایی پذیرفته نمی‌شود. قابلیت اجرایی جدید همچنان به APK امضاشده نیاز دارد.

برای انتشار بسته، فایل `content-pack-N.json` را در `updates/content-packs/` قرار دهید و Manifest را بسازید:

```sh
python scripts/create_content_pack_manifest.py \
  --pack-file updates/content-packs/content-pack-2.json \
  --version 2 \
  --min-version-code 6 \
  --description-fa "توضیح کوتاه تغییرات" \
  --description-en "Short update description" \
  --description-ru "Краткое описание обновления"
```

بسته و `manifest.json` تولیدشده را در شاخهٔ `main` ثبت کنید. فایل هر نسخه را نگه دارید، چون هش Manifest دانلود را به محتوای دقیق همان فایل متصل می‌کند. سقف فعلی ۵۱۲ کیلوبایت است و زبان‌های موجود فارسی، انگلیسی و روسی پشتیبانی می‌شوند.
