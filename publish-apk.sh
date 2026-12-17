#!/usr/bin/env bash
# Publish an APK to the hub server on HOME-BIG; ASSAGA HUB on the phones installs it.
#
#   ./publish-apk.sh <file.apk> ["Display name"]
#   ./publish-apk.sh apk/assaga-hub-1.6.apk "ASSAGA HUB"
#   ./publish-apk.sh ~/Projects/noc_app/apk/noc-latest.apk NOC
#
# Writes /data/apks/<package>.apk and <package>.json in the assaga-hub-server
# container (GET /api/v1/updates). The phone installs it when versionCode is
# higher than the installed one, so bump versionCode on every build.
# The APK must be signed with the same key as the installed app.
set -euo pipefail

APK="${1:?usage: $0 <file.apk> [name]}"
HOST="home-big@100.71.129.38"
CONTAINER="assaga-hub-server"
AAPT="$(ls -d "$HOME"/Android/Sdk/build-tools/*/ | sort -V | tail -1)aapt"

badging="$("$AAPT" dump badging "$APK")"
PKG=$(sed -nE "s/^package: name='([^']+)'.*/\1/p" <<<"$badging")
CODE=$(sed -nE "s/^package: .*versionCode='([0-9]+)'.*/\1/p" <<<"$badging")
VER=$(sed -nE "s/^package: .*versionName='([^']*)'.*/\1/p" <<<"$badging")
LABEL=$(sed -nE "s/^application-label:'(.*)'$/\1/p" <<<"$badging" | head -1)
NAME="${2:-${LABEL:-$PKG}}"
SHA=$(sha256sum "$APK" | cut -d' ' -f1)
SIZE=$(stat -c %s "$APK")
[ -n "$PKG" ] && [ -n "$CODE" ] || { echo "Cannot read package/versionCode from $APK" >&2; exit 1; }

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
python3 - "$TMP/$PKG.json" <<EOF
import json, sys, time
json.dump({"package": "$PKG", "name": """$NAME""", "versionCode": $CODE, "versionName": "$VER",
           "sha256": "$SHA", "size": $SIZE, "file": "$PKG.apk", "published": time.time()},
          open(sys.argv[1], "w"), ensure_ascii=False)
EOF
cp "$APK" "$TMP/$PKG.apk"

echo "==> $NAME  $PKG  $VER ($CODE)  $(( SIZE / 1024 )) KB"
ssh -o BatchMode=yes "$HOST" "mkdir -p /tmp/apk-publish"
scp -q "$TMP/$PKG.apk" "$TMP/$PKG.json" "$HOST:/tmp/apk-publish/"
# APK first, manifest last: a phone never sees a manifest for a half-copied file.
ssh -o BatchMode=yes "$HOST" "docker exec $CONTAINER mkdir -p /data/apks \
  && docker cp /tmp/apk-publish/$PKG.apk $CONTAINER:/data/apks/$PKG.apk.tmp \
  && docker exec $CONTAINER mv /data/apks/$PKG.apk.tmp /data/apks/$PKG.apk \
  && docker cp /tmp/apk-publish/$PKG.json $CONTAINER:/data/apks/$PKG.json \
  && rm -f /tmp/apk-publish/$PKG.apk /tmp/apk-publish/$PKG.json"
echo "    published: https://homebox-1.taile5498c.ts.net:20443/api/v1/updates"
