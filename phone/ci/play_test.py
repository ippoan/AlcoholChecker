"""play.py の試験 (Google には送らない)。python3 -m unittest discover phone/ci -p '*_test.py'"""
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(__file__))
import play

COMPANY, PUBLIC = "org.ippoan.employee.ohishi", "org.ippoan.employee"


def track(*codes, status="completed"):
    return {"releases": [{"versionCodes": [str(c) for c in codes], "status": status}]}


class Fake:
    """呼ばれた順を覚え、枠の中身を返す"""

    def __init__(self, tracks):
        self.tracks, self.calls, self.packages, self.uploads = tracks, [], set(), []

    def __call__(self, method, path, body=None, raw=None, kind="application/json"):
        package, rest = path.split("/applications/")[1].split("/", 1)
        self.packages.add(package)
        self.calls.append((method, f"/{rest}", body))
        if raw is not None:
            self.uploads.append((path, kind))
        if path.endswith("/edits"):
            return {"id": "E"}
        if raw is not None:
            return {"versionCode": 40}
        return self.tracks.get(path.rsplit("/", 1)[1], {}) if method == "GET" else {}

    def written(self):
        return [(p, b) for m, p, b in self.calls if m == "PUT"], [p for _, p, _ in self.calls if p.endswith(":commit")]


class PlayTest(unittest.TestCase):
    def run_with(self, tracks, work):
        fake = Fake(tracks)
        with mock.patch.object(play, "call", fake), mock.patch("builtins.print"):
            work()
        return fake

    def test_upload_goes_to_the_test_track_only(self):
        with tempfile.NamedTemporaryFile(suffix=".apk") as apk:
            puts, commits = self.run_with({}, lambda: play.upload(COMPANY, apk.name, "internal")).written()
            self.assertEqual(puts, [("/edits/E/tracks/internal", {"track": "internal", **play.release(40)})])
            self.assertEqual(commits, ["/edits/E:commit"])
            with self.assertRaises(SystemExit):
                self.run_with({}, lambda: play.upload(COMPANY, apk.name, "production"))

    def test_upload_picks_the_endpoint_by_extension(self):
        for package, suffix, port, kind in [
            (COMPANY, ".apk", "apks", "application/vnd.android.package-archive"),
            (PUBLIC, ".aab", "bundles", "application/octet-stream"),
        ]:
            with tempfile.NamedTemporaryFile(suffix=suffix) as file:
                fake = self.run_with({}, lambda: play.upload(package, file.name, "internal"))
            self.assertEqual(fake.uploads, [
                (f"/upload/androidpublisher/v3/applications/{package}/edits/E/{port}?uploadType=media", kind)])
            self.assertEqual(fake.packages, {package})

    def test_refuses_unknown_package_or_extension(self):
        fake = Fake({"internal": track(40)})
        with tempfile.NamedTemporaryFile(suffix=".apk") as apk, tempfile.NamedTemporaryFile(suffix=".zip") as other:
            for work in [
                lambda: play.upload("org.ippoan.other", apk.name, "internal"),
                lambda: play.upload(COMPANY, other.name, "internal"),
                lambda: play.promote("org.ippoan.other", "internal", 40),
            ]:
                with mock.patch.object(play, "call", fake), self.assertRaises(SystemExit):
                    work()
        self.assertEqual(fake.calls, [])

    def test_promote_moves_the_tested_version(self):
        tracks = {"internal": track(40), "production": track(33)}
        puts, commits = self.run_with(tracks, lambda: play.promote(COMPANY, "internal", 40)).written()
        self.assertEqual(puts, [("/edits/E/tracks/production", {"track": "production", **play.release(40)})])
        self.assertEqual(len(commits), 1)

    def test_promote_refuses_untested_or_old_versions(self):
        for tracks, code in [
            ({"internal": track(40)}, 41),
            ({"internal": track(40, status="draft")}, 40),
            ({"internal": track(40), "production": track(40)}, 40),
            ({"internal": track(40), "production": track(41)}, 40),
        ]:
            fake = Fake(tracks)
            with mock.patch.object(play, "call", fake), self.assertRaises(SystemExit):
                play.promote(COMPANY, "internal", code)
            self.assertEqual(fake.written(), ([], []))


if __name__ == "__main__":
    unittest.main()
