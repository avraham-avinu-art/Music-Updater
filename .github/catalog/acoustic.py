"""Build-only Chromaprint cache. Missing evidence never means a different recording."""
import array
import base64
import collections
import gzip
import hashlib
import json
import pathlib
import re
import subprocess
import sys
import unicodedata

VERSION = 1
DAY = 86400000


def key(row):
    return row['source'] + '/' + row['id']


def identity(row):
    return [row.get(k) or '' for k in ('url', 'revision', 'botIdentity', 'md5', 'observedMd5')]


def fingerprint(path):
    raw = subprocess.run(['ffmpeg','-nostdin','-v','error','-xerror','-protocol_whitelist','file',
                          '-f','mp3','-i',str(path),'-map','0:a:0','-f','chromaprint',
                          '-fp_format','raw','pipe:1'], check=True, timeout=45,
                         stdout=subprocess.PIPE).stdout
    if not raw or len(raw)%4:
        raise ValueError('invalid fingerprint')
    return base64.b64encode(raw).decode('ascii')


def frames(encoded):
    values = array.array('I')
    values.frombytes(base64.b64decode(encoded, validate=True))
    if sys.byteorder != 'little':
        values.byteswap()
    return values


def matches(a,b):
    # Align rare landmarks, then require agreement throughout the overlap.
    if min(len(a),len(b)) < max(500, .70*max(len(a),len(b))):
        return False
    index = collections.defaultdict(list)
    for i,v in enumerate(a):
        index[v].append(i)
    votes = collections.Counter(i-j for j,v in enumerate(b) if 0<len(index.get(v,()))<=5 for i in index[v])
    for shift,count in votes.most_common(3):
        if count<12:
            break
        x,y=max(shift,0),max(-shift,0)
        n=min(len(a)-x,len(b)-y)
        if n<.85*min(len(a),len(b)):
            continue
        for k in range(5):
            start,end=k*n//5,(k+1)*n//5
            if len(set(a[x+start:x+end]))<35 or len(set(b[y+start:y+end]))<35:
                break
            if sum((a[x+i]^b[y+i]).bit_count() for i in range(start,end))>.12*32*(end-start):
                break
        else:
            return True
    return False


def tokens(value):
    text=''.join(c for c in unicodedata.normalize('NFKD',value.lower()) if not unicodedata.combining(c))
    return set(re.findall(r'[a-zא-ת]{2,}',text))-set(
        'עם של את זמר הזמר שיר חדש סינגל מקהלת מחרוזת מגיש רשמי הקליפ קליפ לייב official music video live feat the'.split())


def related(a,b):
    artist = tokens(a.get('artist','')) & tokens(b.get('artist',''))
    title = tokens(a.get('title','')) & tokens(b.get('title',''))
    # A first name or promotional words alone must never be enough.
    return bool(artist and title and max(map(len,title))>=3 and (len(artist)>=2 or len(title)>=2 or
                (tokens(a.get('artist',''))==tokens(b.get('artist','')) and max(map(len,artist))>=4)))


class Cache:
    def __init__(self, path, prior, items):
        self.path=path
        self.rows={key(r):r for r in items}
        data=json.loads(gzip.decompress(path.read_bytes())) if path.exists() else {}
        self.records=data.get('records',{})
        self.pending=data.get('pending',{})
        known=data.get('known',{})
        self.known={key(r):identity(r) for r in prior}
        self.known.update(known)
        self.tracks=data.get('tracks',{})
        self.pairs=data.get('pairs',[])
        self.dirty=set()
        for k,row in self.rows.items():
            ident=identity(row)
            old=self.records.get(k)
            if old and (old['identity']!=ident or row.get('size') and row['size']!=old['size']
                        or old['version']!=VERSION):
                del self.records[k]
                self.pending[k]=[0,0]
            if k not in self.known or (k in self.pending and self.known[k]!=ident):
                self.pending[k]=[0,0]
            self.known[k]=ident
            if k in self.records:
                self.pending.pop(k,None)
        self.pairs=[p for p in self.pairs if all(k in self.records for k in p)]

    def capture(self,row,path):
        k=key(row)
        if k not in self.pending:
            return
        size=path.stat().st_size
        if row.get('size') and size!=row['size']:
            raise ValueError('length mismatch')
        digest=hashlib.sha256(path.read_bytes()).hexdigest()
        digest=str(VERSION)+'-'+digest
        if digest not in self.tracks:
            self.tracks[digest]=fingerprint(path)
        self.records[k]=dict(identity=identity(row),size=size,sha=digest,version=VERSION)
        self.pending.pop(k)
        self.dirty.add(k)

    def save(self,links):
        # Incremental matching: index sparse landmarks for cached recordings.
        index=collections.defaultdict(list)
        for k in sorted(self.dirty):
            for v in set(frames(self.tracks[self.records[k]['sha']])[::4]):
                index[v].append(k)
        if index:
            for other,rec in self.records.items():
                b=frames(self.tracks[rec['sha']])
                hits=collections.Counter(k for v in set(b) for k in index.get(v,()))
                for k,count in hits.items():
                    if k==other or count<8 or (other in self.dirty and k>other):
                        continue
                    if matches(frames(self.tracks[self.records[k]['sha']]),b):
                        self.pairs.append(sorted([k,other]))
        self.dirty.clear()
        used={r['sha'] for r in self.records.values()}
        self.tracks={k:v for k,v in self.tracks.items() if k in used}
        data=dict(known=self.known,records=self.records,pending=self.pending,tracks=self.tracks,pairs=self.pairs)
        self.path.write_bytes(gzip.compress(json.dumps(data,sort_keys=True,separators=(',',':')).encode(),mtime=0))
        def ref(k):
            r=self.rows[k]
            return [r['source'],r['id'],r['url'],r.get('revision',''),self.records[k]['size'],r['artist'],r['title'],r.get('botIdentity','')]
        pairs=[[ref(a),ref(b)] for a,b in sorted(self.pairs)
               if a in self.rows and b in self.rows and related(self.rows[a],self.rows[b])]
        links.write_text(json.dumps(pairs,ensure_ascii=False,separators=(',',':')))
        print('Audio cache',len(self.records),'ready,',len(self.pending),'pending,',len(pairs),'supported pairs')
