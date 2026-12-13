#!/usr/bin/env python3
"""A tiny local server for the tests: /items, /echo/*, /graphql, /fail (500) and /slow (3 s)."""
import json
import re
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

COUNTRIES = {"SE": "Sweden", "NO": "Norway"}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _send(self, status, payload):
        data = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        try:
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass    # the client gave up (a step timeout), which is what /slow is for

    def _body(self):
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length).decode() if length else ""

    def _handle(self):
        body = self._body()
        path = self.path
        if path == "/items":
            return self._send(200, {"items": [{"id": 7, "name": "apple"}, {"id": 8, "name": "pear"}]})
        if path.startswith("/echo/"):
            try:
                parsed = json.loads(body) if body else None
            except ValueError:
                parsed = body
            return self._send(200, {"path": path, "method": self.command, "body": parsed,
                                    "headers": {k.lower(): v for k, v in self.headers.items()}, "auth": self.headers.get("Authorization", "")})
        if path == "/graphql":
            payload = json.loads(body)
            code = re.search(r'code:\s*"(\w+)"', payload.get("query", ""))
            return self._send(200, {"data": {"country": {"name": COUNTRIES.get(code.group(1) if code else "", "?")}}, "variables": payload.get("variables")})
        if path == "/fail":
            return self._send(500, {"error": "boom"})
        if path == "/slow":
            time.sleep(3)
            return self._send(200, {"slow": True})
        return self._send(404, {"error": "not found", "path": path})

    do_GET = do_POST = do_PUT = do_DELETE = _handle


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8099
    ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()
