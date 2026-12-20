"""Run the existing test HTTP handler over stdin/stdout without listening sockets."""
import base64
import io
import json
import sys
import threading


def serve(handler):
    lock = threading.Lock()

    def emit(message):
        with lock:
            print(json.dumps(message), flush=True)

    def request(item):
        key = item["id"]

        class Connection:
            def settimeout(self, timeout):
                pass

            def makefile(self, *args):
                return io.BytesIO(base64.b64decode(item["bytes"]))

            def sendall(self, data):
                emit({"id": key, "bytes": base64.b64encode(data).decode()})

        try:
            handler(Connection(), ("127.0.0.1", 0), None)
        finally:
            emit({"id": key, "end": True})

    emit({"ready": True})
    for line in sys.stdin:
        threading.Thread(target=request, args=(json.loads(line),), daemon=True).start()
