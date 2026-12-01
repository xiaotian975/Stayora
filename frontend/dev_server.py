"""Tiny local web server and same-origin API proxy for the Stayora demo UI."""

from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from urllib.parse import urlsplit
import mimetypes


ROOT = Path(__file__).resolve().parent
PORT = 5173


class Handler(SimpleHTTPRequestHandler):
    extensions_map = {
        **mimetypes.types_map,
        ".js": "text/javascript; charset=utf-8",
        ".css": "text/css; charset=utf-8",
        ".html": "text/html; charset=utf-8",
    }

    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=str(ROOT), **kwargs)

    def _backend(self, method):
        path = urlsplit(self.path).path
        if path.startswith(("/auth",)):
            port = 18081
        elif path.startswith(("/hotels", "/room-types")):
            port = 18082
        elif path.startswith("/orders") and path.endswith("/payment"):
            port = 18084
        elif path.startswith(("/orders", "/reservations", "/reservation-requests")):
            port = 18083
        else:
            return False

        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length) if length else None
        headers = {}
        for key in ("Authorization", "Content-Type", "Idempotency-Key"):
            if self.headers.get(key):
                headers[key] = self.headers[key]
        request = Request(
            f"http://127.0.0.1:{port}{self.path}",
            data=body,
            headers=headers,
            method=method,
        )
        try:
            response = urlopen(request, timeout=8)
            status, payload = response.status, response.read()
            content_type = response.headers.get("Content-Type", "application/json")
        except HTTPError as error:
            status, payload = error.code, error.read()
            content_type = error.headers.get("Content-Type", "application/json")
        except (URLError, TimeoutError) as error:
            status = 503
            payload = ('{"message":"Stayora backend is not available: %s"}' % str(error.reason if isinstance(error, URLError) else error)).encode()
            content_type = "application/json; charset=utf-8"

        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
        return True

    def do_GET(self):
        if self._backend("GET"):
            return
        super().do_GET()

    def do_POST(self):
        if self._backend("POST"):
            return
        self.send_error(404)

    def log_message(self, fmt, *args):
        print("[%s] %s" % (self.log_date_time_string(), fmt % args))


if __name__ == "__main__":
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    print(f"Stayora 前端已启动：http://127.0.0.1:{PORT}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
