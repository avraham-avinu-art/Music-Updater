"""Recover missing fields on recent public releases before packaging."""
import email.utils, http.client, json, os, pathlib, re, subprocess, tempfile, time
from urllib import request, parse, error

DAY = 86400000
MAX_FILE = 32 * 1024**2
HOSTS = dict(news='archive.org', bot='shir-bot.ze-kal.top',
             nigun='nigun.pages.dev', shmil='music.newsupdates.click')


def eligible(row, now):
    stamp = row.get('date', 0)
    month = row.get('dateKind') == 'archive-month' and row['source'] == 'bot'
    recent = max(stamp, row.get('firstSeenAt', 0), row.get('dateEnd', 0) if month else 0)
    return (recent >= now - 10*DAY and stamp <= now and
            (month or not row.get('durationMs') or not (row.get('size') or row.get('sizeEstimate'))))


def archive(row, load):
    path = parse.urlsplit(row['url']).path.split('/')
    if len(path)!=4 or path[1]!='download' or not re.fullmatch(r'[a-zA-Z0-9_.-]+',path[2]):
        raise ValueError('archive address')
    doc = load('https://archive.org/metadata/'+path[2])
    if doc['metadata']['identifier']!=path[2]:
        raise ValueError('item changed')
    file, = [x for x in doc['files'] if x['name']==parse.unquote(path[3])]
    return int(file['size']), round(float(file.get('length') or 0)*1000), 0, 'archive-file-metadata'


def media(row, load, fetch):
    url = row['url']
    if row['source']=='bot':
        serial = row['id'][2:]
        if not serial.isdecimal() or parse.urlsplit(url).path.rstrip('/')!='/song/'+serial:
            raise ValueError('not a serial')
        part = load('https://shir-bot.ze-kal.top/assets/data/r2/%s.json'%(int(serial)%64))
        identity, token = part[serial]
        if not identity or identity!=row.get('botIdentity') or not re.fullmatch('[0-9a-f]{32}',token):
            raise ValueError('binding changed')
        url='https://media.shir-bot.ze-kal.top/download/'+token+'.mp3'
    full = not row.get('durationMs')
    with fetch(url, {} if full else {'Range':'bytes=0-1023'}) as response:
        if response.headers.get_content_type()!='audio/mpeg':
            raise ValueError('non-MP3')
        modified = response.headers.get('Last-Modified')
        stamp = int(email.utils.parsedate_to_datetime(modified).timestamp()*1000) if modified else 0
        size = int(response.headers.get('Content-Length',0))
        if response.status==206 and not full:
            match=re.fullmatch('bytes 0-1023/([0-9]+)',response.headers.get('Content-Range',''))
            if not match or len(response.read(1024))!=1024:
                raise ValueError('incorrect range')
            return int(match[1]),0,stamp,'audio-content-range'
        if response.status!=200 or size<=0:
            raise ValueError('missing length')
        if not full or size>MAX_FILE:
            return size,0,stamp,'audio-content-length'
        data=response.read(size+1)
        if len(data)!=size:
            raise ValueError('incomplete file')
    with tempfile.TemporaryDirectory() as folder:
        src=pathlib.Path(folder)/'track.mp3'
        src.write_bytes(data)
        dest=src.with_suffix('.pcm')
        subprocess.run(['ffmpeg','-nostdin','-v','error','-xerror','-protocol_whitelist','file',
                        '-f','mp3','-i',str(src),'-map','0:a:0','-f','s16le','-ac','1','-ar','48000',str(dest)],
                       check=True,timeout=30)
        return size,round(dest.stat().st_size/96),stamp,'full-decoded-audio'


def apply(row, result, now):
    size, duration, modified, method = result
    if size<10000 or row.get('size') and row['size']!=size:
        raise ValueError('length conflict')
    changed=[]
    if not (row.get('size') or row.get('sizeEstimate')):
        row.update(size=size,sizeCheckedAt=now)
        row.setdefault('fileEvidence',{})['size']=[size,'full-file-bytes' if method=='full-decoded-audio' else method,now]
        changed.append('size')
    if 0<duration<DAY and not row.get('durationMs'):
        row.update(durationMs=duration,durationCheckedAt=now)
        row.setdefault('fileEvidence',{})['durationMs']=[duration,method,now]
        changed.append('durationMs')
    if (row['source']=='bot' and row.get('dateKind')=='archive-month' and
            0<row['date']<=modified<=min(now,row.get('dateEnd',0))):
        row.update(date=modified,dateEnd=0,dateKind='source-modified')
        changed.append('date')
    return changed


class Direct(request.HTTPRedirectHandler):
    def redirect_request(self,*args):
        return None


def main():
    path=pathlib.Path('catalog-seed/verified-live.json')
    doc=json.loads(path.read_bytes())
    now=int(time.time()*1000)
    pauses=json.loads(os.getenv('CATALOG_PROVIDER_PAUSES') or '{}')
    only=os.getenv('CATALOG_REFRESH_ONLY')
    opener=request.build_opener(Direct)
    cache={}
    def fetch(url,headers):
        return opener.open(request.Request(url,headers={"User-Agent":"MusicUpdater-Catalog/1.0","Accept":"application/json, audio/mpeg",**headers}),timeout=12)
    def load(url):
        if url not in cache:
            with fetch(url,{}) as resp:
                cache[url]=json.loads(resp.read(4*1024*1024))
        return cache[url]
    attempts={}
    media_pauses=doc.setdefault('recentMediaRetryAt',{})
    deadline=time.monotonic()+240
    for row in sorted(doc['items'],key=lambda r:r.get('date',0),reverse=True):
        src=row['source']
        if len(attempts)>=48 or time.monotonic()>deadline:break
        if src not in HOSTS or only and only!=src or not eligible(row,now):continue
        audit=doc.get('weeklyAudit',{}).get(src,{})
        # A blocked blog month does not block the independent archive.org
        # file inventory. Keep media throttling separate from feed freshness.
        feed_retry=0 if src=='news' and any('Invalid metadata origin' in f.get('error','') for f in audit.get('monthFailures',[])) else int(audit.get('retryAt',0))
        if max(int(pauses.get(src,0)),int(media_pauses.get(src,0)),feed_retry)>now:continue
        url=parse.urlsplit(row['url'])
        if url.scheme!='https' or url.netloc!=HOSTS[src] or not url.path.lower().endswith('.mp3') and src!='bot':continue
        try:
            result=archive(row,load) if src=='news' else media(row,load,fetch)
            attempts[row['id']]=apply(row,result,now)
        except (ValueError,TypeError,KeyError,http.client.HTTPException,OSError,subprocess.SubprocessError,OverflowError) as exc:
            attempts[row['id']]=type(exc).__name__
            if isinstance(exc,error.HTTPError) and (exc.code in (429,403,503) or exc.headers.get('Retry-After')):
                delay=exc.headers.get('Retry-After','')
                until=now+3600000
                if delay:
                    try:
                        requested=now+1000*int(delay) if delay.isdigit() else int(email.utils.parsedate_to_datetime(delay).timestamp()*1000)
                        until=max(until,requested)
                    except (ValueError,TypeError,OverflowError):
                        until=now+DAY
                media_pauses[src]=until
                attempts[row['id']]='HTTP '+str(exc.code)
        time.sleep(.35)
    missing=[r['id'] for r in doc['items'] if eligible(r,now)]
    print('Recent recovery',len(attempts),'attempted,',len(missing),'remaining')
    pathlib.Path('daily-catalog/recent-details.json').write_text(json.dumps(dict(attempts=attempts,remaining=missing)))
    path.write_text(json.dumps(doc,ensure_ascii=False,separators=(',',':')))


if __name__=='__main__':
    main()
