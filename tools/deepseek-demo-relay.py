#!/usr/bin/env python3
"""Temporary loopback relay for the isolated release-APK recording.
Credentials remain in runner env, never in the emulator, artifacts, or logs.
The relay forwards the original screenshot/prompt and returns the upstream response
unchanged, except explicit non-thinking selection. No scripted actions or fallback.
"""
import os, json, time, hashlib, threading, urllib.request, urllib.error
from http.server import HTTPServer, BaseHTTPRequestHandler
from pathlib import Path
KEY=os.environ.get('DEEPSEEK_API_KEY','')
if not KEY: raise SystemExit('Missing temporary DEEPSEEK_API_KEY')
MODEL='deepseek-flash'; ENDPOINT='https://api.deepseek.com/chat/completions'
OUT=Path('recording-evidence'); OUT.mkdir(exist_ok=True)
TRACE=OUT/'deepseek-actual-requests.jsonl'
# Conservative hard cap: 30 calls, each <=10k UTF8 text bytes, one <=1024-token
# screenshot and 300 output tokens. ~0.74 yuan worst-case at current peak rates.
MAX_CALLS=30; CALLS=0
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs): return None
OPENER=urllib.request.build_opener(NoRedirect())
class Relay(BaseHTTPRequestHandler):
    def log_message(self,*args): pass
    def reply(self,code,obj):
        b=json.dumps(obj,ensure_ascii=False).encode();self.send_response(code)
        self.send_header('Content-Type','application/json');self.send_header('Content-Length',str(len(b)));self.end_headers()
        try:self.wfile.write(b)
        except BrokenPipeError:pass
    def do_POST(self):
        global CALLS
        if self.path!='/v1/chat/completions':return self.reply(404,{'error':{'message':'unsupported route'}})
        try:
            n=int(self.headers.get('Content-Length','0'))
            if not 0<n<=2_000_000:return self.reply(400,{'error':{'message':'body size'}})
            body=json.loads(self.rfile.read(n));msgs=body['messages'];imgs=[];textbytes=0
            if not isinstance(msgs,list) or len(msgs)!=2 or body.get('model')!=MODEL:return self.reply(400,{'error':{'message':'invalid model/message schema'}})
            for m in msgs:
                c=m['content']
                if isinstance(c,str):textbytes+=len(c.encode())
                elif isinstance(c,list):
                    for p in c:
                        if p['type']=='text':textbytes+=len(p['text'].encode())
                        elif p['type']=='image_url':
                            u=p['image_url']['url'];assert u.startswith('data:image/jpeg;base64,');imgs.append(hashlib.sha256(u.encode()).hexdigest())
                        else:raise ValueError('unsupported content')
                else:raise ValueError('invalid content')
            if len(imgs)>1 or textbytes>10000 or CALLS>=MAX_CALLS:return self.reply(429,{'error':{'message':'isolated test budget limit reached'}})
            # No externally chosen URL, tools, or headers; use HTTPS official endpoint only.
            payload={'model':MODEL,'messages':msgs,'thinking':{'type':'disabled'},'temperature':0.1,'max_tokens':300,'stream':False}
            CALLS+=1; t=time.monotonic(); status=0; usage={}; action=None; finish=None
            try:
                req=urllib.request.Request(ENDPOINT,data=json.dumps(payload).encode(),headers={'Content-Type':'application/json','Authorization':'Bearer '+KEY})
                with OPENER.open(req,timeout=38) as r:
                    status=r.status; raw=r.read(1_000_001)
                if len(raw)>1_000_000 or KEY.encode() in raw:raise ValueError('unsafe response')
                response=json.loads(raw);usage=response.get('usage',{});choice=response['choices'][0];finish=choice.get('finish_reason')
                try:action=json.loads(choice['message']['content']).get('action')
                except (ValueError,TypeError,KeyError):pass
                self.reply(status,response)
            except urllib.error.HTTPError as e:
                status=e.code;self.reply(400 if status<500 else 502,{'error':{'message':f'Provider HTTP {status}'}})
            except Exception:
                self.reply(502,{'error':{'message':'Provider request failed; no fallback action'}})
            finally:
                entry={'sequence':CALLS,'model':MODEL,'http_status':status,'seconds':round(time.monotonic()-t,3),'image_count':len(imgs),'image_sha256':imgs,'text_bytes':textbytes,'usage':{k:v for k,v in usage.items() if isinstance(v,int)},'action':action if action in {'click','long_press','input','scroll','back','home','open_app','wait','ask_user','done'} else None,'finish_reason':finish if finish in {'stop','length','content_filter'} else None}
                with TRACE.open('a') as f:f.write(json.dumps(entry)+'\n')
                print(json.dumps(entry),flush=True)
        except Exception:self.reply(400,{'error':{'message':'Invalid isolated request'}})
HTTPServer(('127.0.0.1',11434),Relay).serve_forever()
