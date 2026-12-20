#!/usr/bin/env python3
"""Isolated Lean backend for realtime-sync tests. Loopback + temp state only.

Usage: LEAN_STATE_DIR=<tmp> LEAN_BACKEND=<r1_meal_delete.py> \
  python3 local-backend.py <seed.json>
Seed: {"username":..., "password":..., "revision":int, "data":{...}}
Prints "PORT <n>" once listening.
"""
import importlib.util
import json
import os
import pathlib
import sys

seed = None if sys.argv[1] == "resume" else json.loads(pathlib.Path(sys.argv[1]).read_text())
spec = importlib.util.spec_from_file_location("lean_r1_local", os.environ["LEAN_BACKEND"])
mod = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = mod
spec.loader.exec_module(mod)
mod.init(allow_migration=True)
if seed is not None:
  with mod.transaction():
      state = mod.get_auth()
      salt, digest = mod.hash_password(seed["password"])
      mod.new_account(state, seed["username"], seed["username"], salt, digest)
      mod.write_json(mod.user_file(seed["username"]),
                     {"revision": seed["revision"], "data": seed["data"]})
      mod.commit_auth(state)
if os.environ.get("LEAN_TEST_PIPE"):
    from pipe_http import serve
    serve(mod.H)
else:
    server = mod.Server(("127.0.0.1", int(os.environ.get("LEAN_PORT", "0"))), mod.H)
    print("PORT", server.server_port, flush=True)
    server.serve_forever(poll_interval=0.03)
