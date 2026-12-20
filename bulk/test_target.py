"""SCIM stub for the smoke test's private Docker network."""
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import urlsplit, parse_qs
import json


class Target(BaseHTTPRequestHandler):
    def do_GET(self):
        url = urlsplit(self.path)
        field, value = parse_qs(url.query)['filter'][0].split(' eq ', 1)
        row = {'id':url.path.split('/')[-1]+'-test',field:json.loads(value)}
        body = json.dumps({'Resources':[row],'totalResults':1}).encode()
        self.send_response(200)
        self.send_header('Content-Type','application/scim+json')
        self.send_header('Content-Length',str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_PATCH(self):
        data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        if self.path.endswith('/Groups/Groups-test') and 'Users-test' in str(data):
            print(data['Operations'][0]['op'].lower(),flush=True)
        self.send_response(204)
        self.end_headers()

    def log_message(self, *args):
        pass


if __name__ == '__main__':
    HTTPServer(('0.0.0.0',8888),Target).serve_forever()
