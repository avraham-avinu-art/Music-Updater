"""Recover missing fields on recent public releases before packaging."""
import gzip, acoustic, runpy
import email.utils, http.client, json, os, pathlib, re, subprocess, tempfile, time
from urllib import request, parse, error

HEADER_BYTES = 128 * 1024
audio_duration = runpy.run_path(str(pathlib.Path(__file__).resolve().parents[2] /
                                     'scripts/enrich-catalog-file-info.py'))['audio_duration']
DAY = 86400000
MAX_FILE = 32 * 1024**2
HOSTS = dict(news='archive.org', bot='shir-bot.ze-kal.top',
             nigun='nigun.pages.dev', shmil='music.newsupdates.click')


def eligible(row, now):
    stamp = row.get('date', 0)
    month = row.get('dateKind') == 'archive-month' and row['source'] == 'bot'
    recent = max(stamp, row.get('firstSeenAt', 0), row.get('dateEnd', 0) if month else 0)
    return (recent >= now - 10*DAY and stamp <= now and
            (month or not row.get('durationMs') or not (row.get('size') or (row.get('sizeEstimate') and not row.get('calculatedSize')))))


def archive(row, load):
    path = parse.urlsplit(row['url']).path.split('/')
    if len(path)!=4 or path[1]!='download' or not re.fullmatch(r'[a-zA-Z0-9_.-]+',path[2]):
        raise ValueError('archive address')
    doc = load('https://archive.org/metadata/'+path[2])
    if doc['metadata']['identifier']!=path[2]:
        raise ValueError('item changed')
    file, = [x for x in doc['files'] if x['name']==parse.unquote(path[3])]
    return int(file['size']), round(float(file.get('length') or 0)*1000), 0, 'archive-file-metadata'


def media(row, load, fetch, audio=None, force=False):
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
    full = force or not row.get('durationMs')
    large = full and (row.get('size') or 0)>MAX_FILE
    headers = {'Range':f'bytes=0-{HEADER_BYTES-1}'} if large else {} if full else {'Range':'bytes=0-1023'}
    with fetch(url, headers) as response:
        if response.headers.get_content_type()!='audio/mpeg':
            raise ValueError('non-MP3')
        modified = response.headers.get('Last-Modified')
        stamp = int(email.utils.parsedate_to_datetime(modified).timestamp()*1000) if modified else 0
        size = int(response.headers.get('Content-Length',0))
        if response.headers.get("Content-Encoding","identity").lower()!="identity":
            raise ValueError("encoded audio")
        if large and response.status==206:
            if response.headers.get("Content-Range")!=f"bytes 0-{HEADER_BYTES-1}/{row['size']}" or size not in (0,HEADER_BYTES):
                raise ValueError("incorrect range")
            data=response.read(HEADER_BYTES)
            if len(data)!=HEADER_BYTES:
                raise ValueError("incomplete header")
            return row["size"],audio_duration(data),stamp,"verified-audio-header"
        if response.status==206 and not full:
            match=re.fullmatch('bytes 0-1023/([0-9]+)',response.headers.get('Content-Range',''))
            if not match or len(response.read(1024))!=1024:
                raise ValueError('incorrect range')
            return int(match[1]),0,stamp,'audio-content-range'
        if response.status!=200 or size<=0:
            raise ValueError('missing length')
        if full and size>MAX_FILE:
            # A server ignoring Range must not cause an unbounded transfer.
            data=response.read(HEADER_BYTES)
            if len(data)!=HEADER_BYTES:
                raise ValueError("incomplete header")
            return size,audio_duration(data),stamp,"verified-audio-header"
        if not full:
            return size,0,stamp,'audio-content-length'
        data=response.read(size+1)
        if len(data)!=size:
            raise ValueError('incomplete file')
    with tempfile.TemporaryDirectory() as folder:
        src=pathlib.Path(folder)/'track.mp3'
        src.write_bytes(data)
        if audio and (row.get('size') or 0) in (0,size):
            try:
                audio.capture(row,src)
            except (ValueError, OSError, subprocess.SubprocessError) as exc:
                print('Fingerprint unavailable',row['id'],type(exc).__name__)
            if force:
                return size,0,stamp,'audio-content-length'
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
    if not (row.get('size') or (row.get('sizeEstimate') and not row.get('calculatedSize'))):
        row.update(size=size,sizeCheckedAt=now)
        row.pop("calculatedSize",None)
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
    def redirect_request(self,req,fp,code,msg,headers,newurl):
        dest=parse.urlsplit(newurl)
        if (dest.scheme=='https' and req.host.endswith('archive.org')
                and re.fullmatch(r'(?:[a-z0-9-]+\.)*archive\.org',dest.netloc)):
            return super().redirect_request(req,fp,code,msg,headers,newurl)
        return None


def retry_after(exc,now):
    delay=exc.headers.get('Retry-After','')
    if not delay:
        return now+3600000
    try:
        requested=now+1000*int(delay) if delay.isdigit() else int(email.utils.parsedate_to_datetime(delay).timestamp()*1000)
        return max(now+3600000,requested)
    except (ValueError,TypeError,OverflowError):
        return now+DAY


def main():
    path=pathlib.Path('catalog-seed/verified-live.json')
    doc=json.loads(path.read_bytes())
    now=int(time.time()*1000)
    pauses=json.loads(os.getenv('CATALOG_PROVIDER_PAUSES') or '{}')
    only=os.getenv('CATALOG_REFRESH_ONLY')
    recovery=os.getenv('CATALOG_RECOVER_SOURCES','')
    opener=request.build_opener(Direct)
    cache={}
    def fetch(url,headers):
        return opener.open(request.Request(url,headers={"User-Agent":"MusicUpdater-Catalog/1.0","Accept":"application/json, audio/mpeg",**headers}),timeout=12)
    def load(url):
        if url not in cache:
            with fetch(url,{}) as resp:
                cache[url]=json.loads(resp.read(4*1024*1024))
        return cache[url]
    temp=pathlib.Path(os.environ['RUNNER_TEMP'])
    prior=json.loads(gzip.decompress((temp/'prior-catalog.json.gz').read_bytes()))
    audio=acoustic.Cache(temp/'recording-cache.json.gz',prior['items'],doc['items'])
    attempts={}
    media_pauses=doc.setdefault('recentMediaRetryAt',{})
    deadline=time.monotonic()+240
    for row in sorted(doc['items'],key=lambda r:r.get('date',0),reverse=True):
        src=row['source']
        if len(attempts)>=48 or time.monotonic()>deadline:break
        if src=="nigun":continue  # no secondary audio transfers during the daily refresh
        if recovery and src not in recovery.split(","):continue
        if src not in HOSTS or only and only!=src or not eligible(row,now):continue
        audit=doc.get('weeklyAudit',{}).get(src,{})
        # A blocked blog month does not block the independent archive.org
        # file inventory. Keep media throttling separate from feed freshness.
        feed_retry=0 if src=='news' and any('Invalid metadata origin' in f.get('error','') for f in audit.get('monthFailures',[])) else int(audit.get('retryAt',0))
        if max(int(pauses.get(src,0)),int(media_pauses.get(src,0)),feed_retry)>now:continue
        url=parse.urlsplit(row['url'])
        if url.scheme!='https' or url.netloc!=HOSTS[src] or not url.path.lower().endswith('.mp3') and src!='bot':continue
        try:
            result=archive(row,load) if src=='news' else media(row,load,fetch,audio)
            attempts[row['id']]=apply(row,result,now)
        except (ValueError,TypeError,KeyError,http.client.HTTPException,OSError,subprocess.SubprocessError,OverflowError) as exc:
            attempts[row['id']]=type(exc).__name__
            if isinstance(exc,error.HTTPError) and (exc.code in (429,403,503) or exc.headers.get('Retry-After')):
                media_pauses[src]=retry_after(exc,now)
                attempts[row['id']]='HTTP '+str(exc.code)
        time.sleep(.35)
    # Metadata has first claim on the run budget. Never rescan the baseline.
    extra=0
    for k in sorted(list(audio.pending),key=lambda k:audio.pending[k][1]):
        if only or recovery or extra>=6 or len(attempts)+extra>=48 or time.monotonic()>deadline:
            break
        row=audio.rows.get(k)
        if not row or row['id'] in attempts and row['source']!='news':
            continue
        src=row['source']
        if src=="nigun":continue
        tries,due=audio.pending[k]
        if src not in HOSTS or max(due,int(pauses.get(src,0)),int(media_pauses.get(src,0)),
                int(doc.get('weeklyAudit',{}).get(src,{}).get('retryAt',0)))>now:
            continue
        url=parse.urlsplit(row['url'])
        if (url.scheme!='https' or url.netloc!=HOSTS[src] or
                not url.path.lower().endswith('.mp3') and src!='bot' or (row.get('size') or 0)>MAX_FILE):
            continue
        extra+=1
        audio.pending[k]=[tries+1,now+DAY*min(30,2**min(tries,5))]
        try:
            media(row,load,fetch,audio,True)
        except (ValueError,TypeError,KeyError,http.client.HTTPException,OSError,subprocess.SubprocessError,OverflowError) as exc:
            print('Audio deferred',row['id'],type(exc).__name__)
            if isinstance(exc,error.HTTPError) and (exc.code in (429,403,503) or exc.headers.get('Retry-After')):
                media_pauses[src]=retry_after(exc,now)
        time.sleep(.35)
    audio.save(path.with_name('recording-links.json'))
    missing=[r['id'] for r in doc['items'] if eligible(r,now)]
    print('Recent recovery',len(attempts),'attempted,',len(missing),'remaining')
    pathlib.Path('daily-catalog/recent-details.json').write_text(json.dumps(dict(attempts=attempts,remaining=missing)))
    path.write_text(json.dumps(doc,ensure_ascii=False,separators=(',',':')))


if __name__=='__main__':
    main()
