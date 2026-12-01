"""Build a self-contained offline dashboard from daily technical audit snapshots."""
import argparse, json, statistics, html
from pathlib import Path
from datetime import datetime
def main():
    p=argparse.ArgumentParser();p.add_argument('--history',default='seo-history');p.add_argument('--output',default='seo-dashboard.html');a=p.parse_args()
    reports=[]
    for f in sorted(Path(a.history).glob('*.json')):
        r=json.loads(f.read_text())
        if r.get('mode')=='live' or r.get('failed'): reports.append(r)
    reports.sort(key=lambda r:r['date'])
    data=json.dumps(reports,ensure_ascii=False).replace('<','\\u003c').replace('>','\\u003e').replace('&','\\u0026')
    template=Path(__file__).with_name('seo-dashboard.html').read_text()
    Path(a.output).write_text(template.replace('/*__REPORTS__*/[]',data),encoding='utf-8')
if __name__=='__main__':main()
