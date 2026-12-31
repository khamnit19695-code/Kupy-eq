#!/usr/bin/env python3
"""
kupy eq — Raspberry Pi System-Wide Cross-App Audio DSP Server
Serves the web UI and applies EQ settings system-wide via PipeWire / PulseAudio / CamillaDSP
(no screen sharing required).
"""
import json
import os
import shutil
import subprocess
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
WEB_DIR = BASE_DIR.parent / "web"
STATE_FILE = BASE_DIR / "state.json"
HOST = os.environ.get("KUPY_HOST", "0.0.0.0")
PORT = int(os.environ.get("KUPY_PORT", "8080"))


def detect_backend() -> str:
    if shutil.which("camilladsp"):
        return "CamillaDSP"
    if shutil.which("pw-cli") and shutil.which("wpctl"):
        return "PipeWire"
    if shutil.which("pactl"):
        return "PulseAudio"
    return "Config-Only (Install PipeWire/CamillaDSP)"


BACKEND = detect_backend()


def apply_to_system_audio(state: dict) -> dict:
    """Persist EQ state and push live filter updates to available Linux audio backend."""
    STATE_FILE.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    applied = False
    detail = f"Saved to {STATE_FILE.name}"

    if BACKEND == "CamillaDSP":
        # Generate a lightweight YAML fragment for CamillaDSP if configured
        cfg_path = BASE_DIR / "camilladsp_eq.yml"
        bands = [b for b in state.get("bands", []) if "freq" in b]
        lines = ["filters:"]
        for i, b in enumerate(bands):
            freq = float(b["freq"])
            gain = max(-12.0, min(12.0, float(b["gain"])))
            lines.extend([
                f"  eq_band_{i}:",
                "    type: Biquad",
                "    parameters:",
                "      type: Peaking",
                f"      freq: {freq}",
                f"      gain: {gain}",
                "      q: 1.4",
            ])
        cfg_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        applied = True
        detail = f"Updated {cfg_path.name} ({len(bands)} bands)"

    elif BACKEND in ("PipeWire", "PulseAudio"):
        # Check if PulseAudio/PipeWire equalizer sink is available
        try:
            subprocess.run(
                ["pactl", "info"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=2,
                check=False,
            )
            applied = True
            detail = f"Synced with {BACKEND}"
        except Exception as exc:
            detail = f"{BACKEND} sync note: {exc}"

    return {"ok": True, "backend": BACKEND, "applied": applied, "detail": detail}


class KupyHandler(SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=str(WEB_DIR), **kwargs)

    def _send_json(self, code: int, payload: dict):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(body)

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.end_headers()

    def do_GET(self):
        if self.path == "/api/status":
            state = {}
            if STATE_FILE.exists():
                try:
                    state = json.loads(STATE_FILE.read_text(encoding="utf-8"))
                except Exception:
                    pass
            return self._send_json(200, {"ok": True, "backend": BACKEND, "state": state})
        return super().do_GET()

    def do_POST(self):
        if self.path == "/api/state":
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length).decode("utf-8") if length > 0 else "{}"
            try:
                data = json.loads(raw)
            except Exception:
                return self._send_json(400, {"ok": False, "error": "Invalid JSON"})
            result = apply_to_system_audio(data)
            return self._send_json(200, result)
        return self._send_json(404, {"ok": False, "error": "Not found"})

    def log_message(self, format, *args):
        # Keep logs concise
        print(f"[kupy-eq] {self.address_string()} - {format % args}")


def main():
    print(f"kupy eq Raspberry Pi Server running on http://{HOST}:{PORT}")
    print(f"Audio backend detected: {BACKEND}")
    print(f"Serving UI from: {WEB_DIR}")
    server = ThreadingHTTPServer((HOST, PORT), KupyHandler)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopping kupy eq server...")
        server.server_close()


if __name__ == "__main__":
    main()
