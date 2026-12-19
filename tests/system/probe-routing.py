"""Day 28 loopback-only HTTP router and destructive dependency probes in a disposable lab."""
import concurrent.futures as futures
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone

folder = Path(sys.argv[1]).resolve()
def load(name):
    return json.loads((folder/name).read_text(encoding="utf-8-sig"))

cfg, f = load("ports.json"), load("fixture.private.json")
project = cfg["project"]
if not re.fullmatch(r"lasday28-\d{8}-\d{6}-[0-9a-f]{8}", project) or project != 'lasday28-'+folder.parent.name:
    raise ValueError("Day 28 lab required")
ports = {name: int(cfg[name]) for name in ("a", "b")}
nodes = {}
def docker(*args, **opts):
    return subprocess.run(["docker", *args], capture_output=True, text=True, check=True, **opts).stdout.strip()

for svc in ("mysql", "redis", "rabbitmq", "app-a", "app-b"):
    cid = docker("ps","-aq","--filter","label=com.docker.compose.project="+project,
                 "--filter","label=com.docker.compose.service="+svc)
    if not re.fullmatch(r"[a-f0-9]{12,64}",cid):
        raise ValueError(svc)
    nodes[svc] = cid

sql_cmd = ["exec","-i",nodes["mysql"],"sh","-c",
           'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -BN "$MYSQL_DATABASE"']
def sql(query):
    return docker(*sql_cmd,input=query+";\n")

assert sql("SELECT DATABASE()") == "day28_validation"
shutdown_only = sys.argv[2:] == ["shutdown"]
history = load("routing.json")["events"] if shutdown_only else []
mutex = threading.Lock()
def record(operation, **details):
    with mutex:
        history.append(dict(at=datetime.now(timezone.utc).isoformat(), step=operation, **details))
        (folder/"routing.json").write_text(json.dumps(dict(revision=cfg["revision"], events=history),indent=2))

def wait(test, seconds=120):
    end = time.monotonic()+seconds
    while time.monotonic()<end:
        if test():
            return
        time.sleep(.5)
    raise TimeoutError(sys._getframe(1).f_lineno)

def request(port, path, method="GET", data=None, token=None, timeout=20, drop=False):
    client=http.client.HTTPConnection("127.0.0.1",port,timeout=timeout)
    headers={"Content-Type":"application/json"}
    if token:
        headers["Authorization"]="Bearer "+token
    if drop:
        headers["X-Probe-Lost-Reply"]="1"
    try:
        client.request(method,path,data,headers)
        r=client.getresponse()
        return r.status, r.read(), r.getheader("X-Selected")
    finally:
        client.close()

def ready(node):
    try:
        return request(ports[node],"/actuator/health",timeout=3)[0]==200
    except (OSError,http.client.HTTPException):
        return False

# Probe just before selection. Never replay a forwarded write on a different node.
pool = futures.ThreadPoolExecutor(8)
excluded = set()
last = "b"
class Entry(BaseHTTPRequestHandler):
    def log_message(self,*_):
        pass

    def do_GET(self):
        global last
        data=self.rfile.read(int(self.headers.get("Content-Length",0)))
        checks={k:pool.submit(ready,k) for k in ports if k not in excluded}
        available=[k for k,res in checks.items() if res.result()]
        with mutex:
            selected=next((k for k in available if k!=last), available[0] if available else None)
            if selected:
                last=selected
        status,body=503,b'{"code":"NO_READY_INSTANCE"}'
        if selected:
            token=self.headers.get("Authorization","").removeprefix("Bearer ")
            try:
                status,body,_=request(ports[selected],self.path,self.command,data,token)
            except (OSError,http.client.HTTPException):
                status,body=502,b'{"code":"UNKNOWN_RESULT"}'
        drop=self.headers.get("X-Probe-Lost-Reply")=="1"
        record("route",path=self.path,ready=available,node=selected,status=status,drop=drop)
        if drop:
            self.close_connection=True
            return
        self.send_response(status)
        self.send_header("X-Selected",selected or "none")
        self.end_headers()
        self.wfile.write(body)
    do_POST=do_GET

server=ThreadingHTTPServer(("127.0.0.1",0),Entry)
threading.Thread(target=server.serve_forever,daemon=True).start()
def call(path,body=None,*,method="POST",code=None,node=None,drop=False,user=0):
    status,data,chosen=request(server.server_port,path,method,json.dumps(body) if body else None,
                               f["tokens"][user],timeout=30,drop=drop)
    parsed=json.loads(data) if data else {}
    if code:
        assert status==503 and parsed.get("code")==code,(status,parsed.get("code"))
    else:
        assert 200<=status<300,(status,parsed.get("code"),path)
    if node:
        assert node==chosen,(node,chosen)
    return parsed

def create(key,**opts):
    return call("/ticket-orders",dict(requestId=key,sessionId=f["sessionId"],items=[
        dict(zoneId=f["zoneId"],allocationMode="AUTO_ASSIGN",quantity=1,acceptNonAdjacent=True)]),**opts).get("orderId")

def pay(order,**opts):
    return call(f"/ticket-orders/{order}/pay",**opts)

def settle():
    wait(lambda:sql("""SELECT COUNT(*) FROM outbox_event o LEFT JOIN consumer_process p
        ON p.event_id=o.event_id AND p.consumer_name=CASE o.event_type
        WHEN 'PAYMENT_SUCCEEDED' THEN 'payment-notification-v1'
        WHEN 'REFUND_SUCCEEDED' THEN 'refund-notification-v1'
        WHEN 'TICKET_QUALIFICATION_CHANGED' THEN 'ticket-qualification-after-sale-v1' END
        WHERE o.status<>'SENT' OR (o.event_type<>'ORDER_EXPIRED' AND p.event_id IS NULL)""")=="0",180)

def stop(svc):
    docker("stop","-t","15",nodes[svc])
def start(svc):
    docker("start",nodes[svc])
def group(node,name):
    # Restricted management port, no secrets in command arguments or evidence.
    lines=docker("exec",nodes["app-"+node],"sh","-c",
        'wget --tries=1 --timeout=15 --auth-no-challenge --user=prometheus --password="$METRICS_PASSWORD" '
        '-S -O /dev/null http://127.0.0.1:9091/actuator/health/'+name+
        " 2>&1 | awk '/HTTP\\//{print $2}'").strip().splitlines()
    return lines[-1] if lines else "timeout"

def valid_sample(expected):
    values=docker("exec",nodes["app-b"],"sh","-c",
        'wget --tries=1 --timeout=6 --auth-no-challenge --user=prometheus --password="$METRICS_PASSWORD" '
        '-qO- http://127.0.0.1:9091/actuator/prometheus')
    metrics={line.split("{")[0].split()[0]:line.split()[1] for line in values.splitlines()
             if line.startswith(("observability_workload_valid","outbox_pending","outbox_oldest_age_seconds"))}
    return (float(metrics.get("observability_workload_valid","nan"))==int(expected)
            and all(k in metrics and (metrics[k]!="NaN")==expected
                    for k in ("outbox_pending","outbox_oldest_age_seconds")))

def outage(svc,probe):
    record(svc+" down")
    stop(svc)
    wait(lambda:group("b",probe)=="503",50)
    assert group("b","liveness")=="200"
    order=create(svc+"-online")
    pay(order)
    if svc=="rabbitmq":
        pending=create("backpressure")
        time.sleep(18)
        pay(pending,code="MESSAGE_BACKLOG")
        assert sql(f"SELECT status FROM ticket_order WHERE order_id={pending}")=="PENDING_PAYMENT"
    stop("app-a")
    start("app-a")
    wait(lambda:ready("a"),180)
    wait(lambda:group("a",probe)=="503",50)
    excluded.add("b")
    call("/products/"+str(f["productId"]),method="GET",node="a")
    cold=create(svc+"-cold",node="a")
    if svc=="redis":
        pay(cold,node="a")
    excluded.clear()
    record(svc+" cold and running passed")
    start(svc)
    wait(lambda:group("a",probe)=="200" and group("b",probe)=="200")
    settle()
    if svc=="rabbitmq":
        time.sleep(17)
        pay(cold)
        pay(pending)
    settle()
    record(svc+" recovered")

def shutdown(force):
    kind="kill" if force else "term"
    # Hold one order lock, so SIGTERM and SIGKILL are exercised with a real transaction in flight.
    sale=create(kind+"-pay")
    returned=create(kind+"-refund")
    ticket=pay(returned)["tickets"][0]["ticketId"]
    refund=call("/ticket-refunds",dict(orderId=returned,ticketIds=[ticket],requestId=kind,reason="shutdown"))["refundId"]
    settle()
    excluded.add("b")
    query=f"START TRANSACTION; SELECT order_id FROM ticket_order WHERE order_id IN ({sale},{returned}) FOR UPDATE; SELECT SLEEP(7); COMMIT"
    barrier=pool.submit(sql,query)
    wait(lambda:sql("SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE INFO LIKE 'SELECT SLEEP(7)%'")=="1",10)
    def submit(fn,*args):
        try:
            return fn(*args)["status"]
        except (AssertionError,OSError) as problem:
            if not force:
                raise
            return "unconfirmed"
    payjob=pool.submit(submit,pay,sale)
    refundjob=pool.submit(submit,call,f"/ticket-refunds/{refund}/process")
    wait(lambda:int(sql("SELECT COUNT(*) FROM performance_schema.data_lock_waits"))>=2,5)
    excluded.add("a")
    excluded.discard("b")
    begin=time.monotonic()
    def terminate():
        if force:
            docker("kill",nodes["app-a"])
        else:
            docker("stop","--time","35",nodes["app-a"])
        return round(time.monotonic()-begin,3)
    exiting=pool.submit(terminate)
    routed=create(kind+"-switch",node="b")
    pay(routed,node="b")
    seconds=exiting.result()
    barrier.result()
    status=[payjob.result(),refundjob.result()]
    exitcode=int(docker("inspect","--format","{{.State.ExitCode}}",nodes["app-a"]))
    record(kind,seconds=seconds,exitCode=exitcode,orders=status)
    if not force:
        assert seconds<35 and exitcode in (0,143) and status==["PAID","SUCCEEDED"]
    else:
        assert exitcode==137
        state=call(f"/ticket-orders/{sale}",method="GET",node="b")["status"]
        record("inspect original",status=state)
        assert state in ("PAID","PENDING_PAYMENT")
        # The forcibly stopped owner cannot release the 10 s deduplication lease.
        time.sleep(max(0,11-(time.monotonic()-begin)))
    # Resolve the same IDs on the other instance. Never create a replacement order.
    wait(lambda:sql(f"SELECT COUNT(*) FROM outbox_event WHERE status<>'SENT'")=="0",150)
    assert pay(sale,node="b")["status"]=="PAID"
    assert call(f"/ticket-refunds/{refund}/process",node="b")["status"]=="SUCCEEDED"
    settle()
    assert sql(f"SELECT COUNT(*) FROM ticket_refund_request WHERE order_id={returned} AND status='SUCCEEDED'")=="1"
    assert sql(f"SELECT COUNT(*) FROM outbox_event WHERE aggregate_id={sale} AND event_type='PAYMENT_SUCCEEDED'")=="1"
    start("app-a")
    wait(lambda:ready("a"),180)
    excluded.clear()

def dependencies():
    create("baseline-a",node="a")
    create("baseline-b",node="b")
    sql("SET GLOBAL read_only=ON")
    try:
        time.sleep(2)
        create("readonly",code="NO_READY_INSTANCE")
        assert group("a","liveness")=="200"
        status,_,_=request(ports["a"],"/ticket-orders","POST",b"{}",f["tokens"][0])
        assert status==503
        record("read-only blocked",direct=status)
    finally:
        sql("SET GLOBAL read_only=OFF")
    wait(lambda:ready("a") and ready("b"))
    wait(lambda:valid_sample(True))
    stop("mysql")
    try:
        time.sleep(2)
        create("mysql-down",code="NO_READY_INSTANCE")
        assert group("b","liveness")=="200"
        wait(lambda:valid_sample(False),75)
        record("invalid sample confirmed")
    finally:
        start("mysql")
    wait(lambda:ready("a") and ready("b"))
    wait(lambda:valid_sample(True))
    assert sql("SELECT COUNT(*) FROM ticket_order")=="2"
    order=create("lost-ack")
    try:
        pay(order,drop=True)
        raise AssertionError("Expected suppressed reply")
    except http.client.RemoteDisconnected:
        pass
    assert call(f"/ticket-orders/{order}",method="GET")["status"]=="PAID"
    assert pay(order)["status"]=="PAID"
    settle()
    assert sql(f"SELECT COUNT(*) FROM outbox_event WHERE event_type='PAYMENT_SUCCEEDED' AND aggregate_id={order}")=="1"
    record("lost response verified")
    outage("redis","cache")
    outage("rabbitmq","messaging")

try:
    if not shutdown_only:
        dependencies()
        record("dependency probes passed")
        sys.exit(0)
    assert history[-1]["step"]=="dependency probes passed"
    wait(lambda:ready("a") and ready("b"),180)
    record("default admission restored")
    shutdown(False)
    shutdown(True)
    settle()
    assert sql("SELECT COUNT(*) FROM consumer_failure")=="0"
    assert sql("SELECT COUNT(*) FROM outbox_event WHERE status<>'SENT'")=="0"
    assert sql("SELECT COUNT(*) FROM ticket_order WHERE status='PAID'")=="10"
    assert sql("SELECT COUNT(*) FROM ticket_order WHERE status='REFUNDED'")=="2"
    assert sql("SELECT COUNT(*) FROM outbox_event WHERE event_type='PAYMENT_SUCCEEDED'")=="12"
    record("final",paid=10,refunded=2,events=int(sql("SELECT COUNT(*) FROM outbox_event")))
finally:
    server.shutdown()
    pool.shutdown()
