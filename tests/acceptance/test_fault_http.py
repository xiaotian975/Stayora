"""Exercise the real bootstrap HTTP helper and its failure/cleanup paths without Docker."""
import concurrent.futures
import http.client
import json
import socket
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from fault_suite import FaultSuite, http_request


class FaultHttpTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        test = self
        self.health_attempts = 0

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                if self.path == '/actuator/health':
                    test.health_attempts += 1
                    if test.health_attempts == 1:
                        self.close_connection = True
                        return
                    body = {'status': 'UP'}
                elif self.path == '/status':
                    body = {'errors': [], 'events': [], 'hits': {}}
                else:
                    body = {'ok': True}
                self.reply(body)

            def do_POST(self):
                content = self.rfile.read(int(self.headers.get('Content-Length', 0)))
                self.reply({'received': json.loads(content), 'authorizationPresent': bool(self.headers.get('Authorization'))})

            def reply(self, body):
                data = json.dumps(body).encode()
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self.close_server)
        self.base = 'http://127.0.0.1:' + str(self.server.server_port)
        self.suite = FaultSuite(Path(self.temp.name) / 'faults-20261203-200141-332')
        self.addCleanup(lambda: self.suite.workers.shutdown(wait=False, cancel_futures=True))
        self.suite.ports['user-service'] = self.server.server_port

    def close_server(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)

    def test_real_get_uses_standard_http_module(self):
        self.assertEqual(http_request(self.base + '/hello'), (200, {'ok': True}))

    def test_real_post_transmits_json_and_auth_header(self):
        code, body = http_request(self.base + '/echo', 'POST', {'order': 'fixture'}, {'Authorization': 'Bearer fixture'})
        self.assertEqual(code, 200)
        self.assertEqual(body, {'received': {'order': 'fixture'}, 'authorizationPresent': True})

    def test_health_retries_a_real_closed_connection(self):
        self.suite.ready('user-service')
        self.assertEqual(self.health_attempts, 2)

    def test_real_agent_status_request_uses_same_helper(self):
        self.suite.agents['reserve-service'] = self.server.server_port
        self.assertEqual(self.suite.control('reserve-service')['errors'], [])

    def test_control_connection_failure_cannot_prevent_docker_cleanup(self):
        self.suite.added = True
        commands = []

        def docker(*args, **kwargs):
            commands.append(args)
            return subprocess.CompletedProcess(args, 0, b'')

        with patch.object(self.suite, 'control', side_effect=http.client.RemoteDisconnected('fixture')):
            with patch.object(self.suite, 'docker', side_effect=docker):
                self.assertEqual(self.suite.cleanup(), 0)
        self.assertEqual(commands[-1][:2], ('down', '--volumes'))

    def test_startup_failure_retains_traceback_and_never_reports_pass(self):
        with patch.object(self.suite, 'setup', side_effect=http.client.RemoteDisconnected('fixture')):
            with self.assertRaises(RuntimeError):
                self.suite.execute()
        report = json.loads((self.suite.evidence / 'summary.json').read_text())
        self.assertFalse(report['passed'])
        self.assertEqual(report['failure']['phase'], 'startup')
        self.assertEqual(report['cleanupExitCode'], 0)
        self.assertIn('RemoteDisconnected', (self.suite.evidence / 'failure-error.log').read_text())


if __name__ == '__main__':
    unittest.main()
