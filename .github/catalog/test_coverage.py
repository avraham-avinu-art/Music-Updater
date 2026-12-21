import sys,sqlite3,json,tempfile,subprocess,pathlib
with tempfile.TemporaryDirectory() as d:
 p=pathlib.Path(d)
 db=sqlite3.connect(p/'db')
 db.execute('create table items(source,id)')
 db.execute('create table catalog_duplicate_index(source,id)')
 items=[dict(source=s,id='i'+s,url='https://example.org',durationMs=150000) for s in ['bot','news','nigun','shmil']]
 for r in items:
  for t in ['items','catalog_duplicate_index']: db.execute('insert into '+t+' values (?,?)',(r['source'],r['id']))
 db.commit()
 (p/'prior').write_text(json.dumps(dict(items=items)))
 items[1]['durationMs']=0
 (p/'next').write_text(json.dumps(dict(items=items,weeklyAudit={r['source']:dict(status='verified') for r in items})))
 cmd=[sys.executable,'scripts/verify-daily-catalog.py','--prior',p/'prior','--snapshot',p/'next','--db',p/'db','--report',p/'report']
 result=subprocess.check_output(cmd)
 assert result.count(b'::warning')==1
 assert json.loads((p/'report').read_text())['bySource']['news']['retainedFields']['durationMs']['lost']==1
 print('coverage OK')
