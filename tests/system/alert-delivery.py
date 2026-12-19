"""Test the actual rule file with disposable metric sources and an Alertmanager v2 receiver."""
import json
import re
import subprocess
import sys
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from urllib.request import build_opener, ProxyHandler

root=Path(__file__).resolve().parents[2]
folder=Path(sys.argv[1]).resolve()
folder.mkdir(parents=True,exist_ok=False)
rules=root/"deploy/observability/alerts/las-backend.yml"
alerts={k:{} for k in re.findall(r"- alert: (\w+)",rules.read_text())}
net="las-alert-"+uuid.uuid4().hex[:10]
containers=[]
local=build_opener(ProxyHandler({}))

def now():
    return datetime.now(timezone.utc).isoformat()
def docker(*cmd):
    return subprocess.check_output(["docker",*cmd],text=True).strip()
def run(port,*args):
    cid=docker("run","-d","--pull","never","--network",net,"-p",f"127.0.0.1::{port}",*args)
    containers.append(cid)
    return "http://"+docker("port",cid,str(port)+"/tcp")
def data():
    return json.load(local.open(prom+"/api/v1/alerts",timeout=4))["data"]["alerts"]
def capture():
    for item in data():
        name=item["labels"]["alertname"]
        alerts[name].setdefault("active",item["activeAt"])
        alerts[name].setdefault(item["state"],now())
    for line in docker("logs",containers[0]).splitlines():
        if " [" not in line:
            continue
        received,raw=line.split(" ",1)
        for item in json.loads(raw):
            t=datetime.fromisoformat(received)
            end=datetime.fromisoformat(item["endsAt"].replace("Z","+00:00"))
            key="resolved" if end<=t else "received"
            alerts[item["labels"]["alertname"]].setdefault(key,received)
    (folder/"timeline.json").write_text(json.dumps(result,indent=2))
def await_all(key):
    for _ in range(105):
        capture()
        if all(key in row for row in alerts.values()):
            return
        time.sleep(2)
    raise TimeoutError(str([k for k,v in alerts.items() if key not in v]))

config=folder/"prom.yml"
config.write_text("""global:
  scrape_interval: 2s
  evaluation_interval: 2s
rule_files: [/tmp/las-rules.yml]
alerting:
  alertmanagers:
    - static_configs:
        - targets: ['receiver:8080']
scrape_configs:
  - job_name: las-backend
    static_configs:
      - targets: ['receiver:8080','receiver:8081']
  - job_name: las-rabbitmq
    static_configs:
      - targets: ['receiver:8080']
""")
docker("network","create",net)
try:
    receiver=run(8080,"--network-alias","receiver","-v",str(root/"tests/fixtures/day28/AlertProbe.java")+":/tmp/AlertProbe.java:ro",
                 "maven:3.9.9-eclipse-temurin-23","java","/tmp/AlertProbe.java")
    for i in range(30):
        try:
            local.open(receiver+"/off",timeout=2).close()
            break
        except OSError:
            time.sleep(1)
    prom=run(9090,"-v",str(config)+":/tmp/las-prom.yml:ro","-v",str(rules)+":/tmp/las-rules.yml:ro",
             "prom/prometheus:v3.5.0","--config.file=/tmp/las-prom.yml")
    time.sleep(20)
    assert not data(),data()
    result={"alerts":alerts,"injected":now()}
    local.open(receiver+"/on").close()
    await_all("received")
    result["cleared"]=now()
    local.open(receiver+"/off").close()
    await_all("resolved")
    assert not data()
    print(len(alerts),"alerts delivered and resolved")
finally:
    for cid in reversed(containers):
        docker("stop","-t","5",cid)
        docker("rm",cid)
    docker("network","rm",net)
