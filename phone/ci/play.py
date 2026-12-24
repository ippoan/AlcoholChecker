#!/usr/bin/env python3
"""社員アプリ (会社用、Play の限定公開) を Google Play Developer API で配る。

  play.py upload <apk> <枠>        APK を上げて、枠 (internal = 内部テスト、alpha = クローズドテスト) に出す
  play.py promote <枠> <versionCode>  その枠に出ている版を、上げ直さずに製品版へ出す

鍵は環境変数 PLAY_TOKEN (短い時間だけ使える access token)。ログには出さない。
"""
import json
import os
import sys
import urllib.error
import urllib.request

PACKAGE = "org.ippoan.employee.ohishi"
API = "https://androidpublisher.googleapis.com"
APP = f"/androidpublisher/v3/applications/{PACKAGE}"
TEST_TRACKS = ("internal", "alpha")


def call(method, path, body=None, raw=None):
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
    kind = "application/vnd.android.package-archive" if raw is not None else "application/json"
    request = urllib.request.Request(API + path, data=data, method=method, headers={
        "Authorization": f"Bearer {os.environ['PLAY_TOKEN']}", "Content-Type": kind,
    })
    try:
        with urllib.request.urlopen(request, timeout=300) as response:
            return json.loads(response.read() or b"{}")
    except urllib.error.HTTPError as e:
        sys.exit(f"{method} {path.split('?')[0]}: HTTP {e.code}\n{e.read().decode(errors='replace')[:2000]}")


def release(code):
    return {"releases": [{"versionCodes": [str(code)], "status": "completed"}]}


def released_codes(track):
    """枠で配り終えた版 (途中・下書きは数えない)"""
    return {int(c) for r in track.get("releases", []) if r.get("status") == "completed" for c in r.get("versionCodes", [])}


def upload(apk, track):
    if track not in TEST_TRACKS:
        sys.exit(f"テストの枠ではない: {track}")
    with open(apk, "rb") as f:
        content = f.read()
    edit = call("POST", f"{APP}/edits", {})["id"]
    code = call("POST", f"/upload{APP}/edits/{edit}/apks?uploadType=media", raw=content)["versionCode"]
    call("PUT", f"{APP}/edits/{edit}/tracks/{track}", {"track": track, **release(code)})
    call("POST", f"{APP}/edits/{edit}:commit")
    print(f"{track} に versionCode {code} を出した")


def promote(track, code):
    if track not in TEST_TRACKS:
        sys.exit(f"テストの枠ではない: {track}")
    edit = call("POST", f"{APP}/edits", {})["id"]
    # 試した版だけを出す。古い版へ戻すこともしない (Play は小さい versionCode を配らない)
    if code not in released_codes(call("GET", f"{APP}/edits/{edit}/tracks/{track}")):
        sys.exit(f"versionCode {code} は {track} に出ていない")
    now = max(released_codes(call("GET", f"{APP}/edits/{edit}/tracks/production")), default=0)
    if code <= now:
        sys.exit(f"製品版はもう versionCode {now}")
    call("PUT", f"{APP}/edits/{edit}/tracks/production", {"track": "production", **release(code)})
    call("POST", f"{APP}/edits/{edit}:commit")
    print(f"製品版に versionCode {code} を出した (前は {now})")


if __name__ == "__main__":
    args = sys.argv[1:]
    if len(args) == 3 and args[0] == "upload":
        upload(args[1], args[2])
    elif len(args) == 3 and args[0] == "promote" and args[2].isdigit():
        promote(args[1], int(args[2]))
    else:
        sys.exit(__doc__)
