# ASSAGA HUB API (v1)

ASSAGA HUB הוא הצומת שמחבר את כל האפליקציות בשרת HOME-BIG לטלפון:

```
 אפליקציה (HOME GUARD, NOC, …) ──publish──▶  hub-server (HOME-BIG)  ──SSE──▶  אפליקציית ASSAGA HUB בטלפון
          ▲   ◀── manifest / status / action ──┘        ▲   └── devices ──▶ אפליקציות      │
          └──────────────────────────────────────────────┴──────── report (סוללה, WiFi, IP) ┘
```

- שרת ה-HUB: `server/hub_server.py` (Python stdlib, SQLite). רץ ב-HOME-BIG על `127.0.0.1:8820`,
  חשוף ב-tailnet ב-`https://homebox-1.taile5498c.ts.net:20443`.
- אפליקציות באותו שרת מדברות איתו ישירות דרך `http://127.0.0.1:8820`.
- כל התשובות JSON ב-UTF-8. זמנים הם שניות Unix (float).

## 1. אפליקציה ← HUB (עם טוקן)

לכל אפליקציה יש טוקן ב-`data/apps.json` של שרת ה-HUB (נוצר אוטומטית). שולחים אותו ככה:
`Authorization: Bearer <token>`.

### `POST /api/v1/publish` – שליחת התראה לטלפון
```json
{ "kind": "device_arrive",          // סוג האירוע, חופשי (לסינון ולהשתקה)
  "level": "info",                   // info | warn | alert   (alert = צליל חזק / עוקף שקט)
  "title": "📱 Nothing-Phone-2 התחבר",
  "body": "10.0.0.4 · היה מנותק 6 שעות",
  "url": "/#device=7a:27:f0:a0:66:63",  // אופציונלי: נתיב בתוך האפליקציה שייפתח בלחיצה
  "tag": "dev-7a:27:f0:a0:66:63",       // אופציונלי: התראה עם אותו tag מחליפה את הקודמת
  "silent": false,                      // true = נשמר בתיבת ההתראות בלי להקפיץ בטלפון
  "data": { }                           // אופציונלי: כל מידע נוסף
}
```
תשובה: `{"ok": true, "id": 123}`.

### `GET /api/v1/devices` – מה הטלפונים דיווחו
```json
{ "devices": [ { "id": "a1b2…", "name": "Nothing Phone (2)", "last_seen": 1797070000.1,
                 "report": { "battery": 82, "charging": false, "network": "wifi",
                             "local_ip": "10.0.0.4", "app_version": "1.2", "ts": 1797070000.1 } } ] }
```
`last_seen` מתעדכן בכל דיווח ובכל חיבור של זרם ההתראות. טלפון עם `network: "wifi"` ו-`local_ip` ברשת הבית נמצא בבית.

## 2. HUB ← אפליקציה (אופציונלי, בלי טוקן)

שרת ה-HUB בודק כל 60 שניות את `base_url` של כל אפליקציה ב-`apps.json`. מה שלא קיים פשוט מדולג.

| נתיב | מה מחזירים |
|---|---|
| `GET /hub/v1/manifest` | `{"id","name","version","actions":[{"id","title","confirm"?}],"kinds":[{"id","title"}]}` |
| `GET /hub/v1/status` | `{"summary":"4 מחוברים · אתה בבית","level":"ok|warn|alert","items":[{"title","subtitle","state":"on|off|warn"}]}` (עד 8 פריטים) |
| `POST /hub/v1/action` | גוף `{"action":"scan","params":{}}` ← `{"ok":true,"message":"…"}` |

## 3. טלפון ← HUB (בתוך ה-tailnet, בלי טוקן)

| נתיב | תיאור |
|---|---|
| `GET /api/v1/stream?since=<id>` | SSE. כל אירוע: `id: <id>` + `event: notify` + `data: <event json>`. פעימה (`: ping`) כל 20 שניות. מכבד גם `Last-Event-ID`. שולחים `device=<id>` כדי לעדכן `last_seen`. |
| `GET /api/v1/events?since=<id>&limit=50&app=<id>` | היסטוריה, מהחדש לישן: `{"events":[…], "last_id": 123}` |
| `GET /api/v1/apps` | `{"apps":[{"id","name","reachable","manifest","status","status_ts"}]}` |
| `POST /api/v1/apps/<id>/action` | `{"action","params"}`, מועבר ל-`/hub/v1/action` של האפליקציה |
| `POST /api/v1/report` | `{"device":{"id","name"},"report":{"battery","charging","network","local_ip","app_version"}}` |

אירוע (`event json`):
`{"id","ts","app","app_name","kind","level","title","body","url","tag","silent","data"}`

## עדכוני אפליקציות (מ-1.6, בלי טוקן)
| נתיב | תיאור |
|---|---|
| `GET /api/v1/updates` | `{"apps":[{"package","name","versionCode","versionName","sha256","size","file","published","url"}]}` |
| `GET /api/v1/updates/<package>.apk` | קובץ ה-APK |
מפרסמים עם `publish-apk.sh` (קבצים ב-`DATA/apks/<package>.apk` + `.json`).

## 4. בתוך WebView של ה-HUB (קיים מגרסה 1.0)
`window.AssagaHub`: `notify(title, body)`, `vibrate(ms)`, `toast(text)`, `openApp(id)`, `saveDataUrl(...)`, `platform()`, `version()`.

## הוספת אפליקציה חדשה ל-HUB
1. מוסיפים אותה ל-`data/apps.json` בשרת ה-HUB (`id`, `name`, `base_url` פנימי). טוקן נוצר באתחול הבא.
2. נותנים לאפליקציה את `HUB_URL=http://127.0.0.1:8820` ואת `HUB_TOKEN`.
3. שולחים `publish` כשקורה משהו. אם רוצים סטטוס ופעולות, מממשים את `/hub/v1/*`.
