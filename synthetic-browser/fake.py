import json, uuid
from http.server import HTTPServer, BaseHTTPRequestHandler
count = 0
class Handler(BaseHTTPRequestHandler):
 def log_message(self, *args): pass
 def do_GET(self):
  self.send_response(200); self.end_headers(); self.wfile.write(str(count).encode())
 def do_POST(self):
  global count
  count += 1
  data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
  ctx = data['context']; scope = ctx['scope']; ref = 'execution:synthetic-' + str(uuid.uuid4())
  summary = '금리가 오르면 채권 가격이 하락할 수 있습니다.' if count == 1 else '목표 가격은 120입니다.'
  candidate = {'summary':summary,'observations':['채권 가격의 변동 가능성을 살펴볼 수 있습니다.'],'assumptions':['다른 조건이 같다고 가정합니다.'],'nextChecks':['채권의 만기와 위험을 확인하세요.'],'evidenceNote':'합성 예시를 바탕으로 한 일반적인 설명입니다.'}
  c = dict(ctx, executionReference=ref, contextVersion='1')
  def item(id, kind, sources, producer): return {'evidenceId':id,'kind':kind,'sourceReferences':sources,'producerReference':producer,'observedAt':'2026-10-29T01:00:00Z','executionReference':ref,'scopeReference':scope,'schemaVersion':'1'}
  result = {'outcome':'success','executionReference':ref,'interpretation':json.dumps(candidate,ensure_ascii=False),'warnings':[],'usage':{'inputTokens':11,'outputTokens':22,'totalTokens':33},'evidence':{'context':c,'items':[item('evidence:fact-1','STRUCTURED_PRODUCT_FACT',['finance:question'],'finance.synthetic-tool'),item('evidence:interpretation-1','MODEL_INTERPRETATION',['evidence:fact-1'],'model.synthetic-gateway')]}}
  body=json.dumps(result,ensure_ascii=False).encode(); self.send_response(200); self.send_header('Content-Type','application/json'); self.send_header('Content-Length',str(len(body))); self.end_headers(); self.wfile.write(body)
HTTPServer(('127.0.0.1',33575),Handler).serve_forever()
