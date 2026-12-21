"""Run the actual nightly decision script with synthetic reports and no provider requests."""
import datetime
import gzip
import zoneinfo
import json
import os
import pathlib
import subprocess
import tempfile
import unittest
import yaml

WORKFLOWS=pathlib.Path(__file__).resolve().parents[1]/"workflows"
class UniqueLoader(yaml.SafeLoader):
    def construct_mapping(self,node,deep=False):
        keys=[k.value for k,_ in node.value]
        if len(keys)!=len(set(keys)):
            raise ValueError(f"Repeated YAML key at {node.start_mark}")
        return super().construct_mapping(node,deep)

class NightlyTests(unittest.TestCase):
    def test_unique_keys(self):
        for path in WORKFLOWS.glob("*.yml"):
            with self.subTest(workflow=path.name):
                yaml.load(path.read_text(),Loader=UniqueLoader)
    def test_night_window_and_archive(self):
        steps=yaml.load((WORKFLOWS/"daily-catalog-refresh.yml").read_text(),Loader=UniqueLoader)["jobs"]["refresh"]["steps"]
        for step in steps:
            if "run" in step:subprocess.run(["bash","-n"],input=step["run"],text=True,check=True)
        decision=next(s["run"] for s in steps if s.get("id")=="due")
        persist=steps[-1]["run"].split('if [ "$NIGHTLY_CATALOG" = true ]; then')[1].split("fi\n")[0]
        for month,hour,complete in [(1,4,True),(7,5,True),(7,5,False),(1,12,False)]:
            with self.subTest(month=month,hour=hour,complete=complete),tempfile.TemporaryDirectory() as d:
                local=datetime.datetime(2026,month,1,hour,tzinfo=zoneinfo.ZoneInfo("Asia/Jerusalem"))
                now=int(local.timestamp()*1000)
                day=str(local.date()-datetime.timedelta(days=1))
                tmp=pathlib.Path(d)
                report={s:dict(refresh="verified",lastVerifiedAt=now) for s in ("bot","news","nigun","shmil")}
                (tmp/"prior-catalog-report.json").write_text(json.dumps(dict(bySource=report)))
                entry=dict(checkedAt=now,months={"month":["track"]})
                doc=dict(weeklyCheckedAt=now,weeklySourceCheckedAt={"bot":now},weeklyAudit={"bot":{"status":"verified"}},botDailyArchive={day:entry} if complete else {})
                raw=gzip.compress(json.dumps(doc).encode())
                (tmp/"prior-catalog.json.gz").write_bytes(raw)
                (tmp/"daily-catalog").mkdir()
                (tmp/"catalog-publish").mkdir()
                (tmp/"daily-catalog/verified-live.json.gz").write_bytes(raw)
                env=dict(os.environ,RUNNER_TEMP=d,GITHUB_OUTPUT=d+"/out",GITHUB_ENV=d+"/env",NIGHTLY_CATALOG="true",
                         NIGHT_RECOVERY="true",CATALOG_PROVIDER_PAUSES="{}")
                subprocess.run(["bash","-e","-c",decision.replace("int(time.time()*1000)",str(now))],cwd=d,env=env,check=True)
                self.assertEqual((tmp/"out").read_text().strip(),"run="+str(not complete).lower())
                subprocess.run(["bash","-e","-c",persist],cwd=d,env=env,check=True)
                path=tmp/"catalog-publish"/"bot-observations"/(day+".json.gz")
                self.assertEqual(path.exists(),complete)
                if complete:self.assertEqual(json.loads(gzip.decompress(path.read_bytes())),entry)
    def test_news_continuation(self):
        from unittest.mock import patch
        steps=yaml.load((WORKFLOWS/"daily-catalog-refresh.yml").read_text(),Loader=UniqueLoader)["jobs"]["refresh"]["steps"]
        script=next(s["run"] for s in steps if "Continuing incomplete source" in s.get("run","")).split("<<'PY'\n")[1].rsplit("\nPY",1)[0]
        for total,expected in [(11,0),(12,0),(13,1),(25,2),(53,4)]:
            calls=[]
            def snapshot():
                n=min(total,12*(1+len(calls)))
                return json.dumps(dict(weeklyCheckedAt=1,newsArticleChecks={str(k):1 for k in range(n)},
                    weeklyAudit=dict(news=dict(status="verified" if n==total else "partial",attemptedAt=1,articleRequests=12))))
            def run(args,check,env):
                self.assertEqual(env["CATALOG_REFRESH_ONLY"],"news")
                self.assertEqual(env["CATALOG_RECOVER_SOURCES"],"news")
                calls.append(args)
            with patch("time.sleep"),patch("pathlib.Path.read_bytes",side_effect=snapshot),patch("subprocess.run",side_effect=run):
                exec(script,{})
            self.assertEqual(len(calls),expected)
    def test_source_recovery(self):
        from unittest.mock import patch
        steps=yaml.load((WORKFLOWS/"daily-catalog-refresh.yml").read_text(),Loader=UniqueLoader)["jobs"]["refresh"]["steps"]
        script=next(s["run"] for s in steps if "Continuing incomplete source" in s.get("run","")).split("<<'PY'\n")[1].rsplit("\nPY",1)[0]
        for source in ("news","nigun","bot","shmil"):
            for status,reason,until,expected in [("partial","",0,1),("verified","",0,0),("retained","HTTP 502",0,1),("partial","HTTP 429",0,0),("partial","",9999999999999,0)]:
                rows={k:dict(status="verified") for k in ("news","nigun","bot","shmil")}
                rows[source]=dict(status=status,error=reason,retryAt=until)
                doc=json.dumps(dict(weeklyCheckedAt=1,weeklyAudit=rows))
                with patch("time.sleep"),patch("pathlib.Path.read_bytes",return_value=doc),patch("subprocess.run") as run,patch.dict(os.environ,{},clear=True):
                    exec(script,{})
                    self.assertEqual(run.call_count,expected)
                    if expected:self.assertEqual(run.call_args.kwargs["env"]["CATALOG_REFRESH_ONLY"],source)
    def test_quiet_feed_requires_retained_head(self):
        steps=yaml.load((WORKFLOWS/"daily-catalog-refresh.yml").read_text(),Loader=UniqueLoader)["jobs"]["refresh"]["steps"]
        s=next(s["run"] for s in steps if "unchanged NewsMusic" in s.get("name",""))
        scope={}
        exec(s[s.index("import datetime"):s.index("p=pathlib")]+s[s.index("def normalized"):s.index("\ntry:")],scope)
        unchanged=scope["unchanged"]
        entry={"title":{"$t":"שם - ובכן אבוא"},"published":{"$t":"2026-12-17T12:00:00Z"},"updated":{"$t":"2026-12-17T12:01:00Z"}}
        t=scope["stamp"](entry,"published")
        rows=[dict(source="news",title="ובכן אבוא",date=t)]
        self.assertTrue(unchanged([entry],t+200000000,rows))
        self.assertFalse(unchanged([],t+200000000,rows))
        self.assertFalse(unchanged([entry],t+200000000,[]))
        self.assertFalse(unchanged([entry],t+1000,rows))
        self.assertFalse(unchanged([dict(entry,updated={"$t":"2026-12-21T12:00:00Z"})],t+200000000,rows))
    def test_schedule(self):
        job=yaml.load((WORKFLOWS/"daily-catalog-refresh.yml").read_text(),Loader=UniqueLoader)
        step=next(s for s in job["jobs"]["refresh"]["steps"] if s.get("id")=="due")
        sources=["bot","shmil","nigun","news"]
        for recovery,missing,paused in [(False,[],[]),(True,[],[]),(True,["bot"],[]),(True,["news","nigun"],[]),(True,["bot"],["bot"]),(True,["news","shmil"],["news"])]:
            with self.subTest(recovery=recovery,missing=missing,paused=paused), tempfile.TemporaryDirectory() as d:
                now=int(datetime.datetime.now().timestamp()*1000)
                tmp=pathlib.Path(d)
                report={s:dict(refresh="verified",lastVerifiedAt=now-172800000 if s in missing else now) for s in sources}
                (tmp/"prior-catalog-report.json").write_text(json.dumps(dict(bySource=report)))
                env=dict(os.environ,RUNNER_TEMP=d,GITHUB_OUTPUT=d+"/out",GITHUB_ENV=d+"/env",
                         NIGHT_RECOVERY=str(recovery).lower(),CATALOG_PROVIDER_PAUSES=json.dumps({s:now+3600000 for s in paused}))
                subprocess.run(["bash","-e","-c",step["run"]],env=env,check=True)
                due=[s for s in sources if s in missing and s not in paused]
                self.assertEqual((tmp/"out").read_text().strip(),"run="+str(not recovery or bool(due)).lower())
                if recovery:self.assertEqual((tmp/"env").read_text().splitlines()[0],"CATALOG_RECOVER_SOURCES="+",".join(due))

if __name__=="__main__":unittest.main()
