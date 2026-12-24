"""play.py の試験 (Google には送らない)。python3 -m unittest discover phone/ci -p '*_test.py'"""
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(__file__))
import play

COMPANY, PUBLIC = "org.ippoan.employee.ohishi", "org.ippoan.employee"
APPS = "/androidpublisher/v3/applications"


NOTES = "点呼の画面を見やすくしました\n不具合を直しました"


def track(*codes, status="completed", **extra):
    return {"releases": [{"versionCodes": [str(c) for c in codes], "status": status, **extra}]}


class Fake:
    """呼ばれた順を覚え、(package, 枠) の中身を返す。上げたファイルの versionCode は sent"""

    def __init__(self, tracks, sent=40):
        self.tracks, self.sent, self.calls, self.bodies = tracks, sent, [], []

    def __call__(self, method, path, body=None, raw=None, kind="application/json"):
        self.calls.append((method, path))
        if raw is not None:
            self.bodies.append((raw, kind))
            return {"versionCode": self.sent}
        if method == "PUT":
            self.bodies.append(body)
        if path.endswith("/edits"):
            return {"id": "E"}
        package, name = path.split("/applications/")[1].split("/edits/E/tracks/") if method == "GET" else ("", "")
        return self.tracks.get((package, name), {})


class PlayTest(unittest.TestCase):
    def setUp(self):
        file = tempfile.NamedTemporaryFile()
        self.addCleanup(file.close)
        file.write(b"app")
        file.flush()
        self.file = file.name
        self.set_notes(f"\n {NOTES} \n")

    def set_notes(self, text):
        env = mock.patch.dict(os.environ, {"RELEASE_NOTES": text})
        env.start()
        self.addCleanup(env.stop)

    def run_with(self, fake, work):
        with mock.patch.object(play, "call", fake), mock.patch("builtins.print") as out:
            work()
        return out.call_args.args[0]

    def refused(self, fake, work):
        with mock.patch.object(play, "call", fake), self.assertRaises(SystemExit):
            work()
        self.assertEqual([c for c in fake.calls if c[0] == "PUT" or c[1].endswith(":commit")], [])

    def test_upload_sends_the_public_bundle_to_the_test_track(self):
        fake = Fake({})
        self.run_with(fake, lambda: play.upload(self.file, "internal"))
        self.assertEqual(fake.calls, [
            ("POST", f"{APPS}/{PUBLIC}/edits"),
            ("POST", f"/upload{APPS}/{PUBLIC}/edits/E/bundles?uploadType=media"),
            ("PUT", f"{APPS}/{PUBLIC}/edits/E/tracks/internal"),
            ("POST", f"{APPS}/{PUBLIC}/edits/E:commit"),
        ])
        self.assertEqual(fake.bodies, [(b"app", "application/octet-stream"), {"track": "internal", **track(40)}])

    def test_refuses_a_track_that_is_not_for_testing(self):
        for work in [
            lambda: play.upload(self.file, "production"),
            lambda: play.release(40, self.file, "production"),
            lambda: play.promote_public(40, "production"),
        ]:
            fake = Fake({(PUBLIC, "production"): track(40)})
            self.refused(fake, work)
            self.assertEqual(fake.calls, [])

    def test_release_writes_only_the_company_production_track(self):
        fake = Fake({(PUBLIC, "internal"): track(40), (COMPANY, "production"): track(33)})
        out = self.run_with(fake, lambda: play.release(40, self.file, "internal"))
        self.assertEqual(fake.calls, [
            ("POST", f"{APPS}/{PUBLIC}/edits"),
            ("GET", f"{APPS}/{PUBLIC}/edits/E/tracks/internal"),
            ("POST", f"{APPS}/{COMPANY}/edits"),
            ("GET", f"{APPS}/{COMPANY}/edits/E/tracks/production"),
            ("POST", f"/upload{APPS}/{COMPANY}/edits/E/apks?uploadType=media"),
            ("PUT", f"{APPS}/{COMPANY}/edits/E/tracks/production"),
            ("POST", f"{APPS}/{COMPANY}/edits/E:commit"),
        ])
        self.assertEqual(fake.bodies, [
            (b"app", "application/vnd.android.package-archive"),
            {"track": "production", **track(40, releaseNotes=[{"language": "ja-JP", "text": NOTES}])}])
        self.assertEqual(out, "org.ippoan.employee.ohishi: 製品版に versionCode 40 を出した (前は 33)")

    def test_release_refuses_empty_or_long_notes_before_calling_play(self):
        tracks = {(PUBLIC, "internal"): track(40)}
        for name, text in [("空", ""), ("空白だけ", " \n "), ("501 文字", "あ" * 501)]:
            with self.subTest(name):
                self.set_notes(text)
                fake = Fake(tracks)
                self.refused(fake, lambda: play.release(40, self.file, "internal"))
                self.assertEqual(fake.calls, [])
        self.set_notes("あ" * 500)
        self.run_with(Fake(tracks), lambda: play.release(40, self.file, "internal"))

    def test_release_refuses_untested_or_old_versions_before_uploading(self):
        tested = {(PUBLIC, "internal"): track(40)}
        for name, tracks in [
            ("公開用で試していない", {(PUBLIC, "internal"): track(39), (COMPANY, "internal"): track(40)}),
            ("下書きのまま", {(PUBLIC, "internal"): track(40, status="draft")}),
            ("今の製品版と同じ", {**tested, (COMPANY, "production"): track(40)}),
            ("今の製品版より古い", {**tested, (COMPANY, "production"): track(41)}),
        ]:
            with self.subTest(name):
                fake = Fake(tracks)
                self.refused(fake, lambda: play.release(40, self.file, "internal"))
                self.assertEqual(fake.bodies, [])

    def test_release_does_not_commit_another_version(self):
        fake = Fake({(PUBLIC, "internal"): track(40)}, sent=39)
        self.refused(fake, lambda: play.release(40, self.file, "internal"))
        self.assertEqual(len(fake.bodies), 1)

    def test_promote_public_writes_only_the_public_production_track(self):
        fake = Fake({(PUBLIC, "internal"): track(40), (PUBLIC, "production"): track(33), (COMPANY, "production"): track(41)})
        out = self.run_with(fake, lambda: play.promote_public(40, "internal"))
        # edit は 1 つだけ。ファイルは上げず、会社用には触らない
        self.assertEqual(fake.calls, [
            ("POST", f"{APPS}/{PUBLIC}/edits"),
            ("GET", f"{APPS}/{PUBLIC}/edits/E/tracks/internal"),
            ("GET", f"{APPS}/{PUBLIC}/edits/E/tracks/production"),
            ("PUT", f"{APPS}/{PUBLIC}/edits/E/tracks/production"),
            ("POST", f"{APPS}/{PUBLIC}/edits/E:commit"),
        ])
        self.assertEqual(fake.bodies, [
            {"track": "production", **track(40, releaseNotes=[{"language": "ja-JP", "text": NOTES}])}])
        self.assertEqual(out, "org.ippoan.employee: 製品版に versionCode 40 を出した (前は 33)")

    def test_promote_public_accepts_the_first_production_release(self):
        out = self.run_with(Fake({(PUBLIC, "internal"): track(40)}), lambda: play.promote_public(40, "internal"))
        self.assertEqual(out, "org.ippoan.employee: 製品版に versionCode 40 を出した (前は 0)")

    def test_promote_public_refuses_empty_or_long_notes_before_calling_play(self):
        for name, text in [("空", ""), ("空白だけ", " \n "), ("501 文字", "あ" * 501)]:
            with self.subTest(name):
                self.set_notes(text)
                fake = Fake({(PUBLIC, "internal"): track(40)})
                self.refused(fake, lambda: play.promote_public(40, "internal"))
                self.assertEqual(fake.calls, [])

    def test_promote_public_refuses_untested_or_old_versions(self):
        tested = {(PUBLIC, "internal"): track(40)}
        for name, tracks in [
            ("試していない", {(PUBLIC, "internal"): track(39), (COMPANY, "internal"): track(40)}),
            ("下書きのまま", {(PUBLIC, "internal"): track(40, status="draft")}),
            ("今の製品版と同じ", {**tested, (PUBLIC, "production"): track(40)}),
            ("今の製品版より古い", {**tested, (PUBLIC, "production"): track(41)}),
        ]:
            with self.subTest(name):
                self.refused(Fake(tracks), lambda: play.promote_public(40, "internal"))


if __name__ == "__main__":
    unittest.main()
