#!/usr/bin/env python3
"""Retry a transient repository transport failure, never override another writer."""
import subprocess,time,unittest,sys
from unittest.mock import Mock
COMMAND=["git","push","origin","HEAD:scan/fresh-missing-20261206"]
def transient(output):
    output=output.lower()
    if any(s in output for s in ("non-fast-forward","fetch first","permission denied","authentication failed","protected branch","repository not found","hook declined")):return False
    return any(s in output for s in ("remote unpack failed: index-pack failed","unable to rename temporary '*.pack'","http 500","http 502","http 503","http 504","returned error: 500","returned error: 502","returned error: 503","returned error: 504","connection reset by peer","remote end hung up unexpectedly","connection timed out"))
def push(run=subprocess.run,sleep=time.sleep):
    for i in range(3):
        result=run(COMMAND,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
        print(result.stdout or "",flush=True)
        if result.returncode==0:return
        if i==2 or not transient(result.stdout or ""):raise subprocess.CalledProcessError(result.returncode,COMMAND,output=result.stdout)
        print("CHECKPOINT_TRANSIENT_RETRY",i+1,flush=True)
        sleep((5,15)[i])
class Tests(unittest.TestCase):
    def test_transient_pack_error(self):
        run=Mock(side_effect=[subprocess.CompletedProcess(COMMAND,1,"remote unpack failed: index-pack failed"),subprocess.CompletedProcess(COMMAND,0,"ok")])
        wait=Mock();push(run,wait);self.assertEqual(run.call_count,2);wait.assert_called_once_with(5)
    def test_actual_remote_pack_rename_error(self):
        message="remote: fatal: unable to rename temporary '*.pack' file\nerror: remote unpack failed: index-pack failed"
        run=Mock(side_effect=[subprocess.CompletedProcess(COMMAND,1,message),subprocess.CompletedProcess(COMMAND,1,message),subprocess.CompletedProcess(COMMAND,0,"ok")])
        wait=Mock();push(run,wait);self.assertEqual(run.call_count,3);self.assertEqual([x.args[0] for x in wait.call_args_list],[5,15])
    def test_conflict_stops_without_force(self):
        run=Mock(return_value=subprocess.CompletedProcess(COMMAND,1,"rejected (non-fast-forward)"))
        with self.assertRaises(subprocess.CalledProcessError):push(run,Mock())
        self.assertEqual(run.call_count,1);self.assertNotIn("--force",COMMAND)
if __name__=="__main__":
    if "--self-test" in sys.argv:unittest.main(argv=[sys.argv[0]])
    else:push()
