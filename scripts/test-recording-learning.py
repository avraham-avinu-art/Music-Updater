"""Independent regressions for build-time learning and the review report."""
import json
import pathlib
import runpy
import sqlite3
import unittest

HERE = pathlib.Path(__file__).parent
learn = runpy.run_path(str(HERE / "catalog-review-policy.py"))["learned_spellings"]
audit = runpy.run_path(str(HERE / "audit-recording-groups.py"))["audit"]


class CatalogLearning(unittest.TestCase):
    def setUp(self):
        self.rows = [dict(id=str(i), artist=artist, title=title, source=source,
                          size=5000000+i//2, durationMs=180000+i*20, date=1700000000000)
                     for i, (artist, source, title) in enumerate(
                         (a, s, t) for t in ("רוח חדשה", "בוקר טוב")
                         for a, s in (("דני פלד", "news"), ("דני פילד", "nigun")))]

    def test_learn_only_repeated_cross_source_spellings(self):
        rows = [dict(r, artist="יונתנ " + r["artist"].split()[-1]) for r in self.rows]
        self.assertEqual(list(learn(rows[:2], [])), [])
        self.assertEqual(len(list(learn(rows, []))), 1)
        self.assertEqual(list(learn(rows, [])), list(learn(rows[::-1], [])))
        self.assertEqual(list(learn(rows, [[rows[0]["artist"], "שם אחר"]])), [])
        self.assertEqual(list(learn([dict(r, source="news") for r in rows], [])), [])
        self.assertEqual(list(learn(rows+[dict(r,artist="יונתנ פאלד") for r in rows[::2]], [])), [])

    def test_review_is_read_only_and_deduplicates_pairs(self):
        db=sqlite3.connect(":memory:")
        db.executescript("CREATE TABLE items(source,id,item); CREATE TABLE catalog_duplicate_index(source,id,smart_group);")
        for row in self.rows:
            db.execute("INSERT INTO items VALUES(?,?,?)",(row["source"],row["id"],json.dumps(row)))
            db.execute("INSERT INTO catalog_duplicate_index VALUES(?,?,?)",(row["source"],row["id"],int(row["id"])%2))
        db.execute("PRAGMA query_only=ON")
        self.assertEqual(len(audit(db)),1)
        self.assertTrue(audit(db)[0]["sameMeasuredSize"])
        db.close()


if __name__ == "__main__":
    unittest.main()
