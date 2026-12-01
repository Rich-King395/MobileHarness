"""Public-tree boundary check; reports paths/codes, never matched content."""
from pathlib import Path
import json
import re
import subprocess

ROOT=Path(__file__).resolve().parents[2]
MODEL_ADDRESS=re.compile(rb'https?://[^\s"\'<>]*(?:token-plan\.|dashscope\.|maas\.|api\.deepseek\.|api\.openai\.com/v1|api\.anthropic\.com/v1)[^\s"\'<>]*',re.I)
EXCLUDED=('local-data/','baselines/','docs/acceptance/','docs/performance/','docs/recovery-study/','docs/local-archive/','docs/previews/')


def check(root=ROOT):
    names=subprocess.check_output(['git','-C',str(root),'ls-files','-z']).decode().split('\0')
    findings=[]
    for name in filter(None,names):
        if name.startswith(EXCLUDED):findings.append({'code':'PRIVATE_RESEARCH_PATH','path':name})
        p=root/name
        if not p.is_file():findings.append({'code':'TRACKED_FILE_MISSING','path':name});continue
        if MODEL_ADDRESS.search(p.read_bytes()):findings.append({'code':'MODEL_SERVICE_ADDRESS','path':name})
    return {'status':'FAIL' if findings else 'PASS','findings':findings,'scope':'Current tracked files; no device or credential access'}


if __name__=='__main__':
    result=check();print(json.dumps(result));raise SystemExit(result['status']!='PASS')
