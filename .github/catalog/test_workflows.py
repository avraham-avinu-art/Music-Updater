"""Run the actual nightly decision script with synthetic reports and no provider requests."""
import datetime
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
