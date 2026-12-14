"""Usage: python scripts/report-visible-gaps.py ../live/catalog-seed/verified-live.json.gz 6ceb439"""
import collections, gzip, json, pathlib, sys
from urllib.parse import quote

def gaps(row):
    fields=[]
    if row['mime'].startswith('audio/') and not row.get('durationMs'):
        fields.append('משך')
    if not (row.get('size') or row.get('sizeEstimate')):
        fields.append('גודל')
    if not row.get('date') or row.get('dateKind') in ('unknown','archive-month'):
        fields.append('תאריך')
    return fields

def main(source, revision):
    with gzip.open(source) as stream:
        rows=json.load(stream)['items']
    assert len(rows)==len({r['id'] for r in rows})
    path=pathlib.Path('reports')/f'missing-{revision}.md'
    old={}
    if path.exists():
        for line in path.read_text().splitlines():
            parts=line.split(' | ')
            if len(parts)==4 and line.startswith('| ') and ':' in parts[0]:
                old[parts[0][2:]]=parts[-1]
    counts=collections.Counter()
    lines=[]
    for r in rows:
        fields=gaps(r)
        if not fields:continue
        counts.update(fields)
        k=r['id']
        title=r['title'].replace('|','&#124;').replace('\n',' ')
        url=quote(r['url'],safe=':/?&=%+-_.')
        status=old.get(k,'— |')
        lines.append(f"| {k} | [{title}]({url}) | {', '.join(fields)} | {status}")
    intro=f"""# חוסרים בקטלוג המוזיקה

גרסה {revision} · {len(lines)} רשומות · {counts['משך']} משכי שמע · {counts['גודל']} גדלים · {counts['תאריך']} תאריכים חסרים

גודל שפורסם באתר המקור נחשב זמין גם כשאין מדידה מדויקת בבתים. כשאין תאריך העלאה, תאריך השינוי ב־Drive משמש לתצוגה.
תוצאת הבדיקה מתייחסת לבדיקה האחרונה של הקישור.

| מזהה | קובץ מקור | חסר | תוצאת בדיקה |
|---|---|---|---|
"""
    path.write_text(intro+'\n'.join(lines)+'\n')
    print(counts,len(lines))
if __name__=='__main__':
    main(*sys.argv[1:])
