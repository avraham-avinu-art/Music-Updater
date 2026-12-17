import base64
import json
import pathlib
import random
import struct
import tempfile
import unittest
from unittest.mock import patch
import acoustic


class RecordingTest(unittest.TestCase):
    def test_incremental(self):
        with tempfile.TemporaryDirectory() as path:
            root=pathlib.Path(path)
            store=root/'cache.gz'
            links=root/'links'
            media=root/'audio'
            media.write_bytes(b'first')
            row=dict(source='bot',id='a',artist='זמר לדוגמה',title='דרך חדשה',url='a')
            same=dict(row,source='news',id='b',url='b')
            unrelated=dict(row,source='news',id='c',url='c',artist='אמן אחר',title='שירת הגליל')
            rng=random.Random(9)
            words=[rng.getrandbits(32) for _ in range(1000)]
            encoded=base64.b64encode(struct.pack('<1000I',*words)).decode()
            current=acoustic.Cache(store,[row],[row,same])
            self.assertEqual(list(current.pending),['news/b'])
            with patch.object(acoustic,'fingerprint',return_value=encoded):
                current.capture(same,media)
            current.save(links)
            current=acoustic.Cache(store,[row,same],[row,same,unrelated,dict(row,id='d')])
            with patch.object(acoustic,'fingerprint',side_effect=AssertionError):
                current.capture(unrelated,media)
                current.capture(dict(row,id='d'),media)
            current.save(links)
            self.assertEqual(len(json.loads(links.read_text())),1)
            same['revision']='changed'
            current=acoustic.Cache(store,[],[same,unrelated])
            self.assertIn('news/b',current.pending)
            current.save(links)
            self.assertEqual(json.loads(links.read_text()),[])
            self.assertTrue(acoustic.matches(words,words[60:]))
            self.assertFalse(acoustic.matches(words,words[:400]+words[:600]))
            self.assertFalse(acoustic.matches([1]*1000,[1]*1000))


if __name__=='__main__':
    unittest.main()
