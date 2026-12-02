"""Audit exported pages or the deployed site. No external dependencies."""
import argparse, concurrent.futures, json, time, urllib.request, urllib.error
from pathlib import Path
from html.parser import HTMLParser
from urllib.parse import urljoin, urlsplit, urldefrag
from xml.etree import ElementTree as ET
from datetime import datetime, timezone

class Page(HTMLParser):
    def __init__(self):
        super().__init__(); self.title=''; self.desc=''; self.canonical=''; self.robots=''; self.h1=0; self.links=[]; self.in_title=False; self.redirect=False
    def handle_starttag(self,tag,attrs):
        a=dict(attrs)
        if tag=='title': self.in_title=True
        if tag=='h1': self.h1+=1
        if tag=='meta':
            if a.get('name','').lower()=='description': self.desc=a.get('content','')
            if a.get('name','').lower()=='robots': self.robots=a.get('content','')
            if a.get('http-equiv','').lower()=='refresh': self.redirect=True
        if tag=='link' and 'canonical' in a.get('rel','').lower().split(): self.canonical=a.get('href','')
        if tag=='a' and a.get('href'): self.links.append(a['href'])
    def handle_endtag(self,tag):
        if tag=='title': self.in_title=False
    def handle_data(self,data):
        if self.in_title: self.title+=data

def inspect(html,url):
    p=Page();p.feed(html);issues=[]
    if not p.title.strip(): issues.append('missing_title')
    if not p.desc.strip(): issues.append('missing_description')
    if p.h1!=1: issues.append('h1_count:'+str(p.h1))
    if not p.canonical: issues.append('missing_canonical')
    elif urljoin(url,p.canonical)!=url: issues.append('canonical_differs')
    return p,issues

def fetch(url):
    start=time.monotonic()
    try:
        req=urllib.request.Request(url,headers={'User-Agent':'Arkhivum-SEO-Monitor/1.0'})
        with urllib.request.urlopen(req,timeout=15) as r:
            return r.status,r.geturl(),r.read(4000000).decode('utf-8','replace'),round((time.monotonic()-start)*1000),r.headers.get('X-Robots-Tag','')
    except urllib.error.HTTPError as e: return e.code,url,'',round((time.monotonic()-start)*1000),''
    except (OSError,ValueError) as e: return 0,url,str(e),round((time.monotonic()-start)*1000),''

def main():
    a=argparse.ArgumentParser();a.add_argument('--base',default='https://arkhivum.ru/');a.add_argument('--root',default='out');a.add_argument('--live',action='store_true');a.add_argument('--strict',action='store_true');a.add_argument('--report',default='seo-report.json');args=a.parse_args()
    base=args.base.rstrip('/')+'/';root=Path(args.root);rows=[];pages={}; broken=[]
    if args.live:
        code,_,xml,_,_=fetch(urljoin(base,'sitemap.xml'))
        if code!=200: raise SystemExit('Sitemap unavailable: '+str(code))
        urls=[e.text for e in ET.fromstring(xml).iter() if e.tag.split('}')[-1]=='loc' and e.text and e.text.startswith(base)]
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex: results=list(ex.map(fetch,urls))
        for url,(code,final,html,ms,robots) in zip(urls,results):
            p,issues=inspect(html,url) if code==200 else (Page(),['http_error'])
            if final!=url: issues.append('redirect')
            if 'noindex' in (robots+' '+p.robots).lower(): issues.append('noindex')
            if ms>2000: issues.append('slow_response')
            pages[url]=p;rows.append(dict(url=url,status=code,response_ms=ms,title=p.title,description=p.desc,issues=issues))
    else:
        for f in sorted(root.rglob('index.html')):
            rel=f.parent.relative_to(root).as_posix()
            if rel.startswith('_') or rel in ('404','500'): continue
            url=urljoin(base,'' if rel=='.' else rel+'/');p,issues=inspect(f.read_text(),url)
            if p.redirect or 'noindex' in p.robots.lower(): continue
            pages[url]=p;rows.append(dict(url=url,title=p.title,description=p.desc,issues=issues))
        if not pages: raise SystemExit('No exported pages')
        ns='http://www.sitemaps.org/schemas/sitemap/0.9';ET.register_namespace('',ns);xml=ET.Element('{'+ns+'}urlset')
        for url in pages: ET.SubElement(ET.SubElement(xml,'{'+ns+'}url'),'{'+ns+'}loc').text=url
        ET.ElementTree(xml).write(root/'sitemap.xml',encoding='utf-8',xml_declaration=True)
    for field in ('title','description'):
        groups={}
        for row in rows:
            if row[field].strip(): groups.setdefault(row[field].strip(),[]).append(row)
        for group in groups.values():
            if len(group)>1:
                for row in group: row['issues'].append('duplicate_'+field)
    targets=set()
    for url,p in pages.items():
        for link in p.links:
            target=urldefrag(urljoin(url,link))[0]
            if target.startswith(base) and target not in pages: targets.add((url,target))
    if args.live:
        unique=sorted({t for _,t in targets})
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex: codes=dict(zip(unique,[r[0] for r in ex.map(fetch,unique)]))
        broken=[dict(source=s,target=t,status=codes[t]) for s,t in sorted(targets) if codes[t]>=400 or codes[t]==0]
    else:
        for source,target in sorted(targets):
            rel=urlsplit(target).path[len(urlsplit(base).path):];f=root/rel
            if not f.is_file() and not (f/'index.html').is_file(): broken.append(dict(source=source,target=target))
    report=dict(date=datetime.now(timezone.utc).isoformat(),mode='live' if args.live else 'export',base=base,page_count=len(rows),pages_with_issues=sum(bool(r['issues']) for r in rows),broken_links=broken,pages=rows)
    Path(args.report).write_text(json.dumps(report,ensure_ascii=False,indent=2))
    print('SEO:',len(rows),'pages;',report['pages_with_issues'],'with warnings;',len(broken),'broken links')
    if args.strict and (report['pages_with_issues'] or broken): raise SystemExit(1)
if __name__=='__main__': main()
