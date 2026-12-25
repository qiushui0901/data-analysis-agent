"""Exercise the packaged server with synthetic data and disposable credentials."""
import base64
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import time
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from contextlib import contextmanager

root = Path(__file__).resolve().parents[1]
jar, = (root / "data-agent-app/target").glob("data-agent-app-*.jar")
password = secrets.token_urlsafe()
accounts = [dict(name=user, tenant=tenant, password=password)
            for user, tenant in [('alice','one'), ('bob','one'), ('eve','two')]]
accounts.append(dict(name="limited",tenant="one",password=password,assistantTools=["REPLY"]))
config = {"agent": {"accounts": accounts, "model": "mock"}}
java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
log = root / "target/smoke.log"
log.parent.mkdir(exist_ok=True)
api = "/api/runs"


def call(path, body=None, user="alice", status=200, **headers):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
    if user:
        headers["Authorization"] = "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()
    headers["Content-Type"] = "application/json"
    connection.request("GET" if body is None else "POST", path,
                       None if body is None else json.dumps(body), headers)
    response = connection.getresponse()
    data = response.read().decode()
    connection.close()
    assert response.status == status, (path, response.status, data[:300])
    return data if "/events" in path else json.loads(data or "{}")


def wait(path, state):
    for _ in range(70):
        run = call(path)
        if run["state"] == state:
            return run
        time.sleep(.1)
    raise AssertionError(run)


@contextmanager
def boot(url):
    global port
    with log.open("w") as out:
        server = subprocess.Popen([java, "-jar", jar, "--server.port=0",
                                   "--spring.datasource.url="+url],
                                  cwd=root, env=dict(os.environ, SPRING_APPLICATION_JSON=json.dumps(config)),
                                  stdout=out, stderr=subprocess.STDOUT)
        try:
            for _ in range(300):
                match = re.search(r"Tomcat started on port (\d+)", log.read_text())
                if match:
                    port = int(match[1])
                    break
                if server.poll() is not None:
                    raise RuntimeError(log.read_text()[-1500:])
                time.sleep(.1)
            else:
                raise TimeoutError(log)
            yield
        finally:
            server.terminate()
            try:
                server.wait(timeout=25)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait()
                raise
    assert "Shutdown completed" in log.read_text()


with tempfile.TemporaryDirectory(dir=log.parent) as temp:
    url="jdbc:h2:file:"+temp+"/agent;DB_CLOSE_ON_EXIT=FALSE"
    with boot(url):
        assert call("/actuator/health", user=None)["status"] == "UP"
        call(api+"/unknown", user=None, status=401)
        body = dict(domainId="ecommerce", goal="GMV", sessionId="s", clientRequestId="a")
        with ThreadPoolExecutor(4) as pool:
            runs = list(pool.map(lambda _: call(api, body, status=202), range(4)))
        assert len({r["runId"] for r in runs}) == 1
        run = runs[0]
        path = api + "/" + run["runId"]
        assert call(api, body, status=202)["runId"] == run["runId"]
        call(api, dict(body, goal="other"), status=409)
        call(api, dict(body, sessionId="other"), status=409)
        for user in ["bob", "eve"]:
            call(path, user=user, status=404)
            call(path+"/events", user=user, status=404)
            call(path+"/charts", user=user, status=404)
            call(path+"/charts", dict(prompt="换图", kind="bar", index=0), user=user, status=404)
            call(path+"/organization", dict(removed=True), user=user, status=404)
            call(path+"/cancel", {}, user=user, status=404)
            call(path+"/clarify", dict(questionId="a", answer="b"), user=user, status=404)
            assert call(api, body, user=user, status=202)["runId"] != run["runId"]
        print("Auth, isolation and idempotency OK")
        assert wait(path, "COMPLETED")["report"]["evidenceCards"]
        events = call(path+"/events")
        ids = lambda data: list(map(int, re.findall(r"^id:(\d+)", data, re.M)))
        seq = ids(events)
        assert "event:done" in events and seq == list(range(1,len(seq)+1)), events[:500]
        assert ids(call(path+"/events", **{"Last-Event-ID":"2"})) == seq[2:]
        assert ids(call(path+"/events?afterSeq=1")) == seq[1:]
        print("Evidence and SSE replay OK", seq)
        for action in ["cancel", "clarify"]:
            data = dict(body, domainId="saas", goal="[clarify] MRR", clientRequestId=action)
            path = api + "/" + call(api, data, status=202)["runId"]
            question = wait(path, "WAITING_USER")["pendingQuestionId"]
            if action == "cancel":
                history = call(path+"/events")
                assert "event:clarify" in history
                cursor = ids(history)[-1]
                with ThreadPoolExecutor(1) as pool:
                    live = pool.submit(call, path+"/events?afterSeq="+str(cursor))
                    time.sleep(.25)
                    assert call(path+"/cancel", {})["state"] == "CANCELLED"
                    tail = live.result()
                    assert "event:done" in tail and ids(tail) == [cursor+1], tail
                call(path+"/clarify", dict(questionId=question, answer="Nov"), status=409)
            else:
                call(path+"/clarify", dict(questionId="wrong", answer="Nov"), status=409)
                call(path+"/clarify", dict(questionId=question, answer="Nov to Dec"))
                assert wait(path, "COMPLETED")["report"]["evidenceCards"]
        assert call("/actuator/metrics/agent.advance")["measurements"]
        print("Cancel, clarify, SaaS and metrics OK")
        first=api+"/"+runs[0]["runId"]
        pending=api+"/"+call(api,dict(data,clientRequestId="restored"),status=202)["runId"]
        edit = dict(prompt="换成折线图", kind="line", index=0)
        assert call(first+"/charts", edit) == edit
        call(first+"/organization", dict(title="saved", pinned=True))
        question=wait(pending,"WAITING_USER")["pendingQuestionId"]
    with boot(url):
        assert call(first+"/events")==events
        assert call(first)["report"]["evidenceCards"]
        assert len(call(api))==4
        assert call(first+"/charts") == [edit]
        assert any(i["title"] == "saved" and i["pinned"] for i in call(api))
        for user in ["bob","eve"]:
            assert len(call(api,user=user))==1
            call(pending,user=user,status=404)
        call(pending+"/clarify",dict(questionId=question,answer="Nov to Dec"))
        assert wait(pending,"COMPLETED")["report"]["evidenceCards"]
        print("File DB restart, history isolation, event replay and pending clarification OK")


assistant=api+"/assistant"
def turn(goal, key, domain="general", parent=None, session="assistant"):
    request=dict(goal=goal,domainId=domain,clientRequestId=key,sessionId=session,replyToTurnId=parent)
    result=call(assistant,request)
    assert call(assistant,request)["runId"]==result["runId"]
    return assistant+"/"+result["runId"]

with tempfile.TemporaryDirectory(dir=log.parent) as temp:
    url="jdbc:h2:file:"+temp+"/assistant;DB_CLOSE_ON_EXIT=FALSE"
    with boot(url):
        for idx,goal in enumerate(["你好","帮我写春节公告","什么是次日留存率","为什么只有部分结果","12*25","删除数据库","最新流水是多少，禁止查库"]):
            t=wait(turn(goal,str(idx)),"COMPLETED")
            assert not t["childId"] and not t["modelCalls"] and not t["report"]["evidenceCards"]
        assert len(call(api))==7
        assert "ANALYSIS" not in call(assistant+"/capabilities",user="limited")
        call(assistant,dict(domainId="ecommerce",sessionId="s",clientRequestId="deny",goal="GMV"),user="limited",status=403)
        call(api,dict(domainId="ecommerce",sessionId="s",clientRequestId="deny",goal="GMV"),user="limited",status=403)
        call(assistant, dict(domainId="private",sessionId="s",clientRequestId="bad",goal="查询销售额"),status=403)
        knowledge=wait(turn("知识库中的GMV规则","k","ecommerce"),"COMPLETED")
        assert knowledge["evidenceRefs"] and not knowledge["childId"]
        path=turn("统计 GMV 并写活动方案和推送文案","mix","ecommerce")
        mixed=wait(path,"COMPLETED")
        assert mixed["childId"] and mixed["evidenceRefs"] and len(mixed["steps"])==3
        call(api+"/"+mixed["runId"]+"/organization",dict(title="project-specific",pinned=True))
        assert all(not i["pinned"] for i in call(api) if i["domainId"]=="general")
        for user in ["bob","eve"]:
            call(path,user=user,status=404)
            call(path+"/cancel",{},user=user,status=404)
        call(assistant,dict(domainId="saas",goal="总结",sessionId="assistant",clientRequestId="x",replyToTurnId=mixed["runId"]),status=404)
        memo=wait(turn("总结刚才的结论","memo","ecommerce",mixed["runId"]),"COMPLETED")
        assert not memo["childId"] and memo["evidenceRefs"]==mixed["evidenceRefs"]
        chart=wait(turn("换成折线图","line","ecommerce",memo["runId"]),"COMPLETED")
        assert not chart["childId"] and chart["chart"]=="line" and chart["sourceTurnId"]==mixed["runId"]
        partial=wait(turn("剔除不存在的维度后算占比","missing","ecommerce",chart["runId"]),"PARTIAL")
        assert partial["childId"] and len(partial["steps"])==1
        retried=call(assistant+"/"+partial["runId"]+"/retry",{})
        assert retried["childId"]==partial["childId"]
        wait(assistant+"/"+partial["runId"],"PARTIAL")
        waiting=turn("[clarify] MRR","pending","saas")
        question=wait(waiting,"WAITING_USER")["pendingQuestionId"]
        print("Assistant direct, status, knowledge, isolation, mixed, reuse, insufficient evidence and retry OK")
    with boot(url):
        assert call(path)["evidenceRefs"]==mixed["evidenceRefs"]
        assert call(waiting)["pendingQuestionId"]==question
        call(waiting+"/cancel",{})
        cancelled=wait(waiting,"CANCELLED")
        wait(api+"/"+cancelled["childId"],"CANCELLED")
        print("Assistant restart and delegated cancellation OK")

key=secrets.token_urlsafe()
seen=[]
started=threading.Event()


class LocalModel(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def do_POST(self):
        req=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert self.path=="/v1/chat/completions"
        assert self.headers["Authorization"]=="Bearer "+key
        assert req["max_tokens"]>0 and "reasoning_effort" not in req
        model=req["model"]
        seen.append(model)
        prompt=req["messages"][-1]["content"]
        if "reject-test" in prompt:
            self.send_error(401,key)
            return
        if "slow-test" in prompt:
            started.set()
            time.sleep(4)
            self.close_connection=True
            return
        if "assistant-good" in prompt:
            content=json.dumps(dict(answer="valid response"))
        elif "bad-test" in prompt:
            content=[]
        elif model=="review":
            content=json.dumps(dict(status="PASS",issues=[],remainingGoal=""))
        elif "evidenceCount: 1" in prompt:
            content=json.dumps(dict(action="FINISH",summary="Synthetic result"))
        else:
            decision=dict(action="CALL_TOOL",tool="sql.query",purpose="Count orders",
                          args=dict(sql="SELECT region, COUNT(*) AS total FROM orders WHERE order_date = '2026-12-20' GROUP BY region"))
            content=[dict(type="text",text=json.dumps(decision))]
        result=dict(model=model,choices=[dict(message=dict(content=content),finish_reason="stop")],
                    usage=dict(prompt_tokens=42,completion_tokens=46))
        self.send_response(200)
        self.send_header("Content-Type","application/json")
        self.end_headers()
        self.wfile.write(json.dumps(result).encode())


with ThreadingHTTPServer(("127.0.0.1",0),LocalModel) as local:
    threading.Thread(target=local.serve_forever,daemon=True).start()
    config["agent"].update(model="openai",planner="plan",reviewer="review",
        **{"api-key":key,"base-url":f"http://127.0.0.1:{local.server_port}/v1","timeout-ms":1000})
    with boot("jdbc:h2:mem:remote;DB_CLOSE_ON_EXIT=FALSE"):
        def create(name):
            return api+"/"+call(api,dict(body,sessionId=name,goal=name,clientRequestId=name),status=202)["runId"]
        assert wait(create("synthetic"),"COMPLETED")["report"]["evidenceCards"]
        assert seen[:3]==["plan","review","plan"],seen
        for name,reason in [("reject-test","401"),("bad-test","文本"),("slow-test","超时")]:
            failed=wait(create(name),"FAILED")
            assert reason in failed["report"]["stopReason"],failed["report"]["stopReason"]
            assert key not in json.dumps(failed)
        count=len(seen)
        status=wait(turn("为什么只有部分结果","local-status"),"COMPLETED")
        assert len(seen)==count and not status["childId"]
        invalid=wait(turn("assistant-invalid","invalid"),"FAILED")
        assert not invalid["childId"] and invalid["modelCalls"]==1
        good=wait(turn("assistant-good","good"),"COMPLETED")
        assert good["report"]["executiveSummary"]=="valid response" and not good["childId"]
        print("Assistant HTTP answer, zero-model status and malformed response fail-closed OK")
        started.clear()
        path=create("slow-test-cancel")
        assert started.wait(3)
        call(path+"/cancel",{})
        wait(path,"CANCELLED")
        print("Local HTTP planner, reviewer, tool, auth, invalid content, timeout and cancel OK")
    local.shutdown()
assert key not in log.read_text()
print("Shutdown OK")
