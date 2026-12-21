import unittest
from recording_review import credits


class CreditTests(unittest.TestCase):
    def test_independent_majority(self):
        rows = [(i,dict(source=str(i),artist=a)) for i,a in enumerate(["אברהם","אברהם","יוסף",""])]
        self.assertEqual(credits(rows),("אברהם","majority"))
        self.assertEqual(credits(rows[1:]*5),(None,"unresolved"))
        rows[1]=(0,rows[1][1])
        self.assertEqual(credits(rows),(None,"unresolved"))

    def test_maximal_agreement(self):
        rows=[(i,dict(source=str(i),artist=a)) for i,a in enumerate(["דוד","דוד יוסף","יוסף"])]
        self.assertEqual(credits(rows),("דוד יוסף","overlap"))
        self.assertEqual(credits([]),(None,"unresolved"))


if __name__=="__main__":
    unittest.main()
