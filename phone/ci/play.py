#!/usr/bin/env python3
"""社員アプリを Google Play Developer API で配る。

  play.py upload <package> <file> <枠>          APK / AAB を上げて、枠 (internal = 内部テスト、alpha = クローズドテスト) に出す
  play.py promote <package> <枠> <versionCode>  その枠に出ている版を、上げ直さずに製品版へ出す

package は org.ippoan.employee.ohishi (会社用、Play の限定公開) か org.ippoan.employee (公開用。新しい公開アプリは AAB だけ)。

鍵は環境変数 PLAY_TOKEN (短い時間だけ使える access token)。ログには出さない。
"""
import json
import os
import sys
import urllib.error
import urllib.request

PACKAGES = ("org.ippoan.employee.ohishi", "org.ippoan.employee")
API = "https://androidpublisher.googleapis.com"
TEST_TRACKS = ("internal", "alpha")
# 拡張子 → (上げる口, Content-Type)
UPLOADS = {
    ".apk": ("apks", "application/vnd.android.package-archive"),
    ".aab": ("bundles", "application/octet-stream"),
}


def call(method, path, body=None, raw=None, kind="application/json"):
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
    request = urllib.request.Request(API + path, data=data, method=method, headers={
        "Authorization": f"Bearer {os.environ['PLAY_TOKEN']}", "Content-Type": kind,
    })
    try:
        with urllib.request.urlopen(request, timeout=300) as response:
            return json.loads(response.read() or b"{}")
    except urllib.error.HTTPError as e:
        sys.exit(f"{method} {path.split('?')[0]}: HTTP {e.code}\n{e.read().decode(errors='replace')[:2000]}")


def app_path(package):
    if package not in PACKAGES:
        sys.exit(f"社員アプリの package ではない: {package}")
    return f"/androidpublisher/v3/applications/{package}"


def release(code):
    return {"releases": [{"versionCodes": [str(code)], "status": "completed"}]}


def released_codes(track):
    """枠で配り終えた版 (途中・下書きは数えない)"""
    return {int(c) for r in track.get("releases", []) if r.get("status") == "completed" for c in r.get("versionCodes", [])}


def upload(package, file, track):
    app = app_path(package)
    if track not in TEST_TRACKS:
        sys.exit(f"テストの枠ではない: {track}")
    extension = os.path.splitext(file)[1]
    if extension not in UPLOADS:
        sys.exit(f"APK でも AAB でもない: {file}")
    port, kind = UPLOADS[extension]
    with open(file, "rb") as f:
        content = f.read()
    edit = call("POST", f"{app}/edits", {})["id"]
    code = call("POST", f"/upload{app}/edits/{edit}/{port}?uploadType=media", raw=content, kind=kind)["versionCode"]
    call("PUT", f"{app}/edits/{edit}/tracks/{track}", {"track": track, **release(code)})
    call("POST", f"{app}/edits/{edit}:commit")
    print(f"{package}: {track} に versionCode {code} を出した")


def promote(package, track, code):
    app = app_path(package)
    if track not in TEST_TRACKS:
        sys.exit(f"テストの枠ではない: {track}")
    edit = call("POST", f"{app}/edits", {})["id"]
    # 試した版だけを出す。古い版へ戻すこともしない (Play は小さい versionCode を配らない)
    if code not in released_codes(call("GET", f"{app}/edits/{edit}/tracks/{track}")):
        sys.exit(f"versionCode {code} は {track} に出ていない")
    now = max(released_codes(call("GET", f"{app}/edits/{edit}/tracks/production")), default=0)
    if code <= now:
        sys.exit(f"製品版はもう versionCode {now}")
    call("PUT", f"{app}/edits/{edit}/tracks/production", {"track": "production", **release(code)})
    call("POST", f"{app}/edits/{edit}:commit")
    print(f"{package}: 製品版に versionCode {code} を出した (前は {now})")


if __name__ == "__main__":
    args = sys.argv[1:]
    if len(args) == 4 and args[0] == "upload":
        upload(args[1], args[2], args[3])
    elif len(args) == 4 and args[0] == "promote" and args[3].isdigit():
        promote(args[1], args[2], int(args[3]))
    else:
        sys.exit(__doc__)
