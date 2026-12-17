# ASSAGA HUB — אפליקציית האב (אנדרואיד)

**לענות למשתמש תמיד בעברית.**

APK נייטיבי (Kotlin + Jetpack Compose) שפותח את כל אפליקציות השרת HOME-BIG
(`https://homebox-1.taile5498c.ts.net:<port>`). Package: `net.assaga.hub`.

## מבנה
| קובץ | תפקיד |
|---|---|
| `Apps.kt` | רשימת האפליקציות (ברירת מחדל + עריכה, נשמר ב-SharedPreferences) |
| `HomeScreen.kt` / `Theme.kt` | מסך הבית (Compose), עיצוב, כרטיס DRIVE |
| `WebAppActivity.kt` | WebView לאפליקציה. מ-1.3: חלון **אחד** (singleTop) בתוך ה-task של ה-HUB, intent עם `NEW_TASK|CLEAR_TOP|SINGLE_TOP`; אפליקציה אחרת → `recreate()`. חזרה סוגרת (`finish`) וחוזרת ל-HUB. זרם MJPEG (`action=stream`) נעצר ב-onStop. file chooser, הורדות, מסך מלא, הרשאות |
| `Shortcuts.kt` / `Icons.kt` | אייקון נפרד לכל אפליקציה במסך הבית (`requestPinShortcut`). מ-1.3 האייקון הוא סמל (`HubApp.icon`, רשימה ב-`AppIcons`, קבצי `res/drawable/ap_*.xml`); `icon` ריק = אותיות |
| `TransferService.kt` | foreground service: העלאה ל-DRIVE (`POST /api/v1/upload` עם cookie של ה-WebView + `x-requested-with: assaga-drive`) והורדות ל-`Download/ASSAGA` |
| `ShareActivity.kt` | "שיתוף ← העלאה ל-DRIVE" מכל אפליקציה → תיקייה `מהטלפון` |
| `HubBridge.kt` | `window.AssagaHub` בדפים: notify, vibrate, toast, openApp, saveDataUrl |
| `HubServer.kt` | לקוח של שרת ה-HUB (`:20443`): אירועים, סטטוס אפליקציות, פעולות, דיווח טלפון. מזהה מכשיר ב-prefs `hub_push` |
| `PushService.kt` | foreground service (`specialUse`): חיבור SSE ל-`/api/v1/stream` ← התראת אנדרואיד (ערוץ לכל אפליקציה `app_<id>`), דיווח סוללה/WiFi/IP כל 10 דק' ובשינוי רשת |
| `BootReceiver.kt` | מפעיל את PushService אחרי הפעלה מחדש/עדכון, ומחדש את משימות ה-SMS |
| `Updater.kt` | עדכונים מרחוק (מ-1.6): רשימה מ-`:20443/api/v1/updates`, הורדה + בדיקת sha256, התקנה ב-PackageInstaller עם `USER_ACTION_NOT_REQUIRED`. כרטיס "עדכונים" במסך הבית, ובדיקה ברקע כל 4 שעות (`UpdateJob`) שמתקינה רק אפליקציות שכבר מותקנות. ה-HUB מעדכן את עצמו אחרון |
| `Tracker.kt` | מיקום ל-KASPER TRACKS במקום OwnTracks (מ-1.7). פרוטוקול OwnTracks HTTP (`POST :12443/pub/<device>`, Basic, מערך `_type: location`), כך ש-TRACKS לא השתנה. "חיבור והפעלה" בכרטיס "מיקום": הרשאות (כולל "כל הזמן") → חיסכון סוללה → מאתר את הטלפון ב-`/api/devices` לפי כתובת ה-Tailscale ויוצר פרטי חיבור (`/credentials`; TRACKS סומך על זהות ה-Tailscale, והסיסמה הישנה של OwnTracks מפסיקה לעבוד). רץ בתוך `PushService` (type `specialUse|location`; השירות רץ גם כשההתראות כבויות). תור SQLite (`tracker.db`) שנמחק רק אחרי 200. תנועה: HIGH_ACCURACY כל 10 שנ'; במקום (4 דק' בלי תזוזה של 50 מ'): BALANCED כל דקה, נקודה לפחות כל 5 דק'. `TrackerJob` (7501) כל 15 דק' מרים את השירות ושולח את התור. בלוק `tracking` בדיווח לשרת ה-HUB ← `watch_tracking` בשרת מתריע (אפליקציה `tracks`) כשאין מיקום 25 דק', נקודות תקועות 40 דק', או אין דיווח 45 דק' |
| `SmsSync.kt` | גיבוי SMS ל-NOC (מ-1.5): סמן `_id` אחרון, העלאה במנות של 300 ל-`$HOST/sms/ingest` עם `X-Sms-Key`. JobScheduler: content trigger על `content://sms` (כל הודעה נכנסת/יוצאת, תוך שניות), periodic כל 30 דק', ו-job מיידי אחרי חיבור. טיוטות ו-failed מדולגות; outbox/queued עוצרות את הסמן עד שנשלחו |

**פרוטוקול האפליקציות ↔ HUB:** `HUB-API.md` (publish, manifest/status/action, devices). שרת ה-HUB: `server/hub_server.py`.
במסך הבית: פעמון ← תיבת התראות + מתג "התראות ברקע"; אריח מציג `status.summary` של האפליקציה במקום התיאור.

## בנייה
JDK 21 ב-`~/.local/jdk-21`, SDK ב-`~/Android/Sdk` (הותקנו מחדש 2026-12-12).
```bash
export JAVA_HOME=~/.local/jdk-21
./gradlew assembleRelease && cp app/build/outputs/apk/release/app-release.apk apk/assaga-hub-<ver>.apk
./gradlew testDebugUnitTest -Proborazzi.test.record=true   # צילומי מסך → app/build/shots/*.png
```
מפתח חתימה: `keystore/` (לא ב-git, **לגבות** — בלעדיו אין עדכון מעל האפליקציה המותקנת).
לכל גרסה: להעלות `versionCode` ב-`app/build.gradle.kts`.

## בדיקה ב-Waydroid
`adb connect <IP>:5555` (IP מ-`waydroid status`). בפעם הראשונה צריך לאשר "USB debugging" בחלון של Waydroid.
`waydroid app install` נכשל בשקט — להשתמש ב-adb.

## אפליקציות בשרת (tailscale serve ב-HOME-BIG, נבדק 2026-12-12)
443 NOC · 8443 TV · 9443 CONTROL · 10443 MUSIC (גם 11443, אותו 8096) · 12443 TRACKS · 13443 FORWARDER ·
14443 I8 · 15443 DRIVE · 16443 גלגל המזל · 17443 RentPass (dev) · 18443 HOME GUARD (WiFi) · 19443 → PRINTER VIEW (`127.0.0.1:8821`, כתובות mjpg-style `/?action=stream|snapshot` לדף המדפסת ב-KASPER CONTROL; ה-hook של netmap שומר על זה) · 21443 PRINTER VIEW.
אפליקציה חדשה ב-`AppStore.defaults` מופיעה גם בטלפונים שכבר שמרו רשימה (`known_defaults`); מה שהמשתמש מחק לא חוזר.

## פריסת תיקון ל-ASSAGA DRIVE (`~/Projects/assaga-drive`)
הקוד בשרת: `/opt/homebox/apps/assaga-drive` (root). השרת שומר קבצים סטטיים בזיכרון → חייבים restart.
כתיבה כ-root דרך docker: `docker run --rm -v /:/host --entrypoint chroot noc-app:latest /host install ...`
restart: `docker run --rm --privileged --pid=host -v /:/host --entrypoint chroot noc-app:latest /host nsenter -t 1 -m -u -i -n -p systemctl restart assaga-drive`
(systemctl בתוך chroot רגיל נכשל — אין bus). גיבוי לפני: `/home/home-big/work/drive-deploy-<stamp>`.

## עדכונים מרחוק (מ-1.6) — לא מעבירים יותר APK
```bash
./publish-apk.sh apk/assaga-hub-<ver>.apk "ASSAGA HUB"     # אחרי העלאת versionCode
./publish-apk.sh ~/Projects/noc_app/apk/noc-latest.apk NOC   # אחרי npm run apk
```
הסקריפט קורא package/versionCode עם aapt ומעתיק ל-`/data/apks/` בקונטיינר `assaga-hub-server`. הטלפון מתקין כש-versionCode גבוה מהמותקן. חייב להיות חתום באותו מפתח.
התקנה בלי אישור רק כשה-HUB הוא ה-installer of record של החבילה. ה-HUB הותקן ב-`adb install -i net.assaga.hub` ולכן מתעדכן לבד. ל-NOC אי אפשר לשנות installer ב-adb (`pm set-installer` נכשל על חתימה שונה), אז העדכון הראשון שלה דרך ה-HUB דורש אישור אחד, ואחריו שקט. צריך גם "התקנת אפליקציות לא מוכרות" ל-HUB (פעם אחת, כפתור בכרטיס).

## גיבוי SMS (מ-1.5)
הנתונים שייכים ל-**NOC** (`~/Projects/noc_app`): כל הודעה נשמרת לפי **מספר הטלפון** של חשבון ה-NOC, ולכל משתמש ב-NOC חייב להיות מספר משלו.
החיבור: דף `/sms` ב-NOC, נפתח מתוך ה-HUB ← "גבה את ה-SMS של הטלפון הזה" ← NOC מנפיק מפתח (`/sms/link`) ← `AssagaHub.smsLink(key, phone, deviceId)` ← בקשת הרשאות READ_SMS + READ_CONTACTS ← העלאה.
`HubBridge.sms*` עונים **רק** בדף של NOC עצמו (https, host של HOME-BIG, פורט 443), כי כל האפליקציות חולקות את ה-bridge. כתובת ההעלאה קבועה בקוד, לא מגיעה מ-JS.
MMS וגם צ'אט (RCS) של Google Messages נשמרים בטבלת `content://mms` (מ-1.6.1, סמן נפרד `mms_last_id`, תאריכים בשניות, טקסט מה-parts, קבצים מצורפים רק כ-[תמונה]/[וידאו]). ה-content trigger מאזין ל-sms, mms ו-mms-sms. הודעה שנמחקה בטלפון נשארת בשרת.
**בדיקה ב-Waydroid** (`app/src/debug/`, לא נכנס ל-release): `DebugSms` מאפשר חיבור מ-adb עם `url` לשרת בדיקה (http מותר רק ב-debug), והוספת הודעות. כדי לכתוב SMS: `adb shell cmd role add-role-holder --user 0 android.app.role.SMS net.assaga.hub`. הוראות בראש הקובץ.

## היסטוריה
- 1.7 (2026-12-17): מיקום ל-KASPER TRACKS במקום OwnTracks (`Tracker.kt`) + שומר בשרת ה-HUB. הרשאות ניתנו ב-adb (`pm grant` + `dumpsys deviceidle whitelist +net.assaga.hub`).
- 1.6.1 (2026-12-17): גיבוי MMS/RCS (הודעה מאנדרואיד אחר הגיעה כ-RCS ולא נכנסה). עלו 246 הודעות.
- 1.6 (2026-12-17): עדכונים מרחוק מהשרת (`Updater.kt`, `publish-apk.sh`, `GET /api/v1/updates` בשרת ה-HUB).
- 1.5 (2026-12-17): גיבוי SMS ל-NOC (`SmsSync.kt`). נבדק ב-Waydroid מול שרת בדיקה: העלאה ראשונה, דילוג על טיוטה, הודעה חדשה עלתה אוטומטית תוך 3 שניות.
- 1.3 (2026-12-13): סמלים במקום אותיות + בוחר סמל בעריכה; כותרת מסך הבית קבועה בגלילה; סוף לשכפול אפליקציות ב-recents (לפני כן document task לכל פתיחה, וחזרה עשתה moveTaskToBack); מצלמת המדפסת (`:19443/?action=stream`) נוספה כברירת מחדל. mjpg-streamer מקבל מעט צופים, ולכן חלונות שנשארו ברקע חסמו אותה.

- 1.4 (2026-12-13): אפליקציית המדפסת עברה ל-PRINTER VIEW (`:21443`). מיגרציה חד-פעמית (`migr_printer_view`) מעבירה כל אפליקציה על `:19443` לכתובת החדשה.

- 1.4.2 (2026-12-13): אייקון האפליקציה = קוביות 3x3 עם רווחים על רקע **לבן**. בטלפון יש icon pack בסגנון iOS (`com.akbon.ios`) שמכווץ אפליקציות שהוא לא מכיר ושם אותן על לוחית לבנה, ולכן רקע כהה נראה כמו "מסגרת". אותו תיקון ב-NOC (`~/Projects/noc_app`, רקע לבן + האותיות מוגדלות דרך `drawable/ic_launcher_fg_large.xml`).
- 1.4.1 (2026-12-13): אפליקציית מדפסת שהמשתמש הוסיף בעצמו על `PRINTER_URL` מקבלת את ה-id `printer` (כמו בשרת ה-HUB), כדי שהתראות והסטטוס באריח יתאימו לה.

## PRINTER VIEW (`printer/`)
לוח בקרה למדפסת שרץ ב-HOME-BIG: `/opt/homebox/apps/printer-view` (root), `printer-view.service` (User=home-big, מפתח `~/.ssh/id_ecdsa_ke`), `127.0.0.1:8821` → `tailscale serve :21443`.
`printer_view.py` (stdlib): חיבור TCP **אחד** ל-`<printer>:8081` (MJPEG גולמי מהמצלמה, בלי דחיסה מחדש) ומחלק לכל הצופים; אם אין 8081 → fallback ל-mjpg_streamer :8080. דלוק תמיד בזמן הדפסה. `?q=lite` = ffmpeg ל-640px/12fps (כפתור HD/SD בדף, מעבר אוטומטי אם פחות מ-12fps במשך 10 שנ').
מצלמה במדפסת: `printer/camera/supervise.sh` → `/usr/data/logitech-camera/supervise.sh` (הישן: `supervise-mjpg.sh`), `camera.conf` = `RES=1024x576` (720p = עד 290KB לפריים, ה-WiFi של המדפסת ~5MB/s → רק ~18fps). v4l2-ctl → FIFO → `nc -l -p 8081`, 50Hz, `wl PM 0`. נמדד: 25fps, max gap 158ms, 0 קפיאות.
**אזהרה:** החלפות רזולוציה מהירות תקעו את בקר ה-USB של המדפסת (0 פריימים גם אחרי reset למצלמה/hub). שחרור בלי לעצור הדפסה: `echo 13500000.otg_new > /sys/bus/platform/drivers/dwc2/unbind` ואז `bind` (ה-USB מחזיק רק את המצלמה; ה-MCU ב-ttyS1, WiFi ב-SDIO). נבדק 2026-12-13 באמצע הדפסה. סטטוס: SSH אחד שמריץ לולאה על `/tmp/klippy_uds` כל שנייה; מטא-דאטה (זמן סלייסר, שכבות, גרם) מקובץ ה-G-code.
`index.html`: קורא את ה-stream ב-fetch (לא `<img>`), מזהה תמונה קפואה אחרי 6 שנ' ומתחבר מחדש, עוצר כשהדף מוסתר. זמן שנותר = שקלול של הערכת הסלייסר וקצב ההדפסה בפועל.
התראות: `Notifier` שולח ל-HUB (`printer` ב-`data/apps.json`, טוקן ב-`/etc/homebox/secrets/printer-view.env`, root 600, נטען ב-EnvironmentFile): התחלה (שקט), השהיה, חידוש (שקט), עוד 10 דק' (אחרי 50%), סיום (alert), ביטול, שגיאה/Klipper shutdown (alert), אין נתונים 2 דק' באמצע הדפסה (alert). אחרי restart לא נשלח כלום עד מעבר מצב אמיתי. `/hub/v1/status` = השורה מתחת לאריח. `TZ=Asia/Jerusalem` ב-unit (השרת ב-UTC).
פריסה: `scp printer/* home-big@…:/tmp/` ← `sudo install -m 644 … /opt/homebox/apps/printer-view/` ← `sudo systemctl restart printer-view` (רק לשינוי ב-.py; index.html נקרא מהדיסק בכל בקשה).

## מגבלות ידועות
- העלאת תיקייה מתוך דף ה-DRIVE (`webkitdirectory`) לא נתמכת ב-WebView → כפתור ההעלאה הנייטיבי בסרגל העליון (תיקייה שלמה, לתיקייה הפתוחה).
- Web Push לא עובד ב-WebView → `AssagaHub.notify()`.
- ברשת ה-VPN של Tailscale מופיע גם TRANSPORT_WIFI → בדיווח ה-IP מדלגים על TRANSPORT_VPN ועל 100.64.0.0/10 (תוקן ב-1.2.1).
- התקנה על הטלפון: מחובר ב-USB (`adb devices` → `f448b25a`, Nothing A065) → `adb -s f448b25a install -r apk/assaga-hub-<ver>.apk`.

## שרת ה-HUB (התראות ו-API בין האפליקציות) – נוסף 2026-12-12
פרוטוקול: `HUB-API.md`. קוד: `server/hub_server.py` (Python stdlib) + `server/docker-compose.yml`.
בשרת: `/opt/homebox/apps/assaga-hub-server` (container `assaga-hub-server`, `127.0.0.1:8820`), חשוף ב-`:20443` (tailscale serve).
פריסה: `scp server/hub_server.py home-big@100.71.129.38:/opt/homebox/apps/assaga-hub-server/ && ssh … docker restart assaga-hub-server`.
טוקנים לאפליקציות: `data/apps.json` (root, נקרא דרך `docker exec assaga-hub-server cat /data/apps.json`).
HOME GUARD מחוברת (`HUB_URL`/`HUB_TOKEN` ב-docker-compose שלה): שולחת חיבור/ניתוק/מכשיר חדש/דריכה, וחושפת `/hub/v1/status|manifest|action`.
