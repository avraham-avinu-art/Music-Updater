import unittest
import recent


class RecentTests(unittest.TestCase):
    def test_archive_exact_name(self):
        row=dict(url='https://archive.org/download/abc/one%20song.mp3')
        doc=dict(metadata=dict(identifier='abc'),files=[
            dict(name='one song_live.mp3',size='30333',length='405'),
            dict(name='one song.mp3',size='10101',length='122.5')])
        self.assertEqual((10101,122500), recent.archive(row,lambda _:doc)[:2])
        doc['files'].append(doc['files'][1])
        with self.assertRaises(ValueError):
            recent.archive(row,lambda _:doc)

    def test_estimate_and_duration_preserved(self):
        r=dict(source='nigun',sizeEstimate=200000,durationMs=250000)
        self.assertEqual([],recent.apply(r,(200111,251000,0,'test'),100))
        self.assertNotIn('size',r)
        self.assertEqual(r['durationMs'],250000)

    def test_calculated_is_not_published(self):
        row=dict(source="news",durationMs=240000,date=100000,sizeEstimate=120000,calculatedSize=True)
        self.assertTrue(recent.eligible(row,100100))
        self.assertEqual(["size"],recent.apply(row,(90000,0,0,"measured"),100100))
        self.assertEqual(90000,row["size"])
        self.assertFalse(recent.eligible(row,100101))
        self.assertNotIn("calculatedSize",row)

    def test_month_only(self):
        r=dict(source='bot',size=10101,durationMs=12345,date=100,dateEnd=300,dateKind='archive-month')
        for timestamp in (99,201,301):
            self.assertEqual([],recent.apply(r,(10101,0,timestamp,'test'),200))
        with self.assertRaises(ValueError):
            recent.apply(r,(10102,0,150,'test'),200)
        self.assertEqual(['date'],recent.apply(r,(10101,0,150,'test'),200))
        self.assertEqual([],recent.apply(r,(10101,0,175,'test'),200))
        self.assertEqual((150,0,'source-modified'),(r['date'],r['dateEnd'],r['dateKind']))

    def test_serial_reused(self):
        row=dict(source='bot',id='s:70000',botIdentity='a'*32,url='https://shir-bot.ze-kal.top/song/70000/')
        with self.assertRaises(ValueError):
            recent.media(row,lambda _:{'70000':['b'*32,'c'*32]},None)


if __name__=='__main__':
    unittest.main()
