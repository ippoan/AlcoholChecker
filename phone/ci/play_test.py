"""play.py の試験 (Google には送らない)。python3 -m unittest discover phone/ci -p '*_test.py'"""
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(__file__))
import play


def track(*codes, status="completed"):
    return {"releases": [{"versionCodes": [str(c) for c in codes], "status": status}]}


class Fake:
    """呼ばれた順を覚え、枠の中身を返す"""

    def __init__(self, tracks):
        self.tracks, self.calls = tracks, []

    def __call__(self, method, path, body=None, raw=None):
        self.calls.append((method, path.split(play.PACKAGE)[1], body))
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
        with tempfile.NamedTemporaryFile() as apk:
            puts, commits = self.run_with({}, lambda: play.upload(apk.name, "internal")).written()
            self.assertEqual(puts, [("/edits/E/tracks/internal", {"track": "internal", **play.release(40)})])
            self.assertEqual(commits, ["/edits/E:commit"])
            with self.assertRaises(SystemExit):
                self.run_with({}, lambda: play.upload(apk.name, "production"))

    def test_promote_moves_the_tested_version(self):
        tracks = {"internal": track(40), "production": track(33)}
        puts, commits = self.run_with(tracks, lambda: play.promote("internal", 40)).written()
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
                play.promote("internal", code)
            self.assertEqual(fake.written(), ([], []))


if __name__ == "__main__":
    unittest.main()
