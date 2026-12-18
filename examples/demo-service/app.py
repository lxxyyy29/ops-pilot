# 示例服务：任意语言同理，只要输出 JSON 日志 + /health + /metrics
import json, time
from http.server import BaseHTTPRequestHandler, HTTPServer
class H(BaseHTTPRequestHandler):
 def do_GET(self):
  if self.path=='/health': body=b'{"status":"UP","service":"demo"}'
  elif self.path=='/metrics': body=b'http_requests_total{service="demo"} 42\n'
  else: body=b'ok'
  self.send_response(200); self.end_headers(); self.wfile.write(body)
 def log_message(self,*a): print(json.dumps({"level":"INFO","service":"demo","msg":self.path,"ts":time.time()}),flush=True)
HTTPServer(('0.0.0.0',18080),H).serve_forever()
