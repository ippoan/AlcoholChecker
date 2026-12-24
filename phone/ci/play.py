#!/usr/bin/env python3
"""社員アプリを Google Play Developer API で配る。

  play.py upload <AAB> <枠>                             公開用の AAB を上げて、テストの枠 (internal = 内部テスト、alpha = クローズドテスト) に出す
  play.py release <versionCode> <APK> <公開用の枠>      公開用のその枠で試した版と同じ番号の会社用の APK を、会社用の製品版へ直接出す

公開用は org.ippoan.employee、会社用は org.ippoan.employee.ohishi (Play の限定公開)。中身は同じで、ID と名前だけが違う。

どちらも、環境変数 RELEASE_NOTES の文 (日本語、500 文字まで) を Play の「新機能」に付ける。
鍵は環境変数 PLAY_TOKEN (短い時間だけ使える access token)。ログには出さない。
"""
import json
import os
import sys
import urllib.error
import urllib.request

PUBLIC, COMPANY = "org.ippoan.employee", "org.ippoan.employee.ohishi"
API = "https://androidpublisher.googleapis.com"
TEST_TRACKS = ("internal", "alpha")
NOTES_MAX = 500  # Play の「新機能」の上限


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


def open_edit(package):
    app = f"/androidpublisher/v3/applications/{package}"
    return f"{app}/edits/" + call("POST", f"{app}/edits", {})["id"]


def send(edit, port, file, kind):
    """ファイルを上げて、Play が読み取った versionCode を返す"""
    with open(file, "rb") as f:
        return call("POST", f"/upload{edit}/{port}?uploadType=media", raw=f.read(), kind=kind)["versionCode"]


def put_out(edit, track, code, notes):
    call("PUT", f"{edit}/tracks/{track}", {
        "track": track, "releases": [{"versionCodes": [str(code)], "status": "completed", "releaseNotes": notes}],
    })
    call("POST", f"{edit}:commit")


def released_codes(edit, track):
    """枠で配り終えた版 (途中・下書きは数えない)"""
    releases = call("GET", f"{edit}/tracks/{track}").get("releases", [])
    return {int(c) for r in releases if r.get("status") == "completed" for c in r.get("versionCodes", [])}


def check_test_track(track):
    if track not in TEST_TRACKS:
        sys.exit(f"テストの枠ではない: {track}")


def release_notes():
    text = os.environ.get("RELEASE_NOTES", "").strip()
    if not text:
        sys.exit("リリースノート (RELEASE_NOTES) が空")
    if len(text) > NOTES_MAX:
        sys.exit(f"リリースノートが {len(text)} 文字ある ({NOTES_MAX} 文字まで)")
    return [{"language": "ja-JP", "text": text}]


def upload(file, track):
    check_test_track(track)
    notes = release_notes()
    edit = open_edit(PUBLIC)
    code = send(edit, "bundles", file, "application/octet-stream")
    put_out(edit, track, code, notes)
    print(f"{PUBLIC}: {track} に versionCode {code} を出した")


def release(code, file, public_track):
    check_test_track(public_track)
    notes = release_notes()
    # 試した版だけを出す。公開用の edit は読むだけで、commit しない
    if code not in released_codes(open_edit(PUBLIC), public_track):
        sys.exit(f"versionCode {code} は公開用の {public_track} に出ていない")
    edit = open_edit(COMPANY)
    # 古い版へは戻さない (Play は小さい versionCode を配らない)
    now = max(released_codes(edit, "production"), default=0)
    if code <= now:
        sys.exit(f"製品版はもう versionCode {now}")
    sent = send(edit, "apks", file, "application/vnd.android.package-archive")
    if sent != code:
        sys.exit(f"APK の versionCode が {sent} で、{code} ではない")
    put_out(edit, "production", code, notes)
    print(f"{COMPANY}: 製品版に versionCode {code} を出した (前は {now})")


if __name__ == "__main__":
    args = sys.argv[1:]
    if len(args) == 3 and args[0] == "upload":
        upload(args[1], args[2])
    elif len(args) == 4 and args[0] == "release" and args[1].isdigit():
        release(int(args[1]), args[2], args[3])
    else:
        sys.exit(__doc__)
