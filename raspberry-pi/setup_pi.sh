#!/usr/bin/env bash
set -euo pipefail

echo "=== kupy eq Raspberry Pi Setup ==="
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

sudo apt-get update -y
sudo apt-get install -y python3 pipewire wireplumber pulseaudio-utils

chmod +x "${SCRIPT_DIR}/server.py"

echo "Installing systemd service..."
sudo cp "${SCRIPT_DIR}/kupy-eq.service" /etc/systemd/system/kupy-eq.service
sudo sed -i "s|/home/pi/kupy-eq-app/raspberry-pi|${SCRIPT_DIR}|g" /etc/systemd/system/kupy-eq.service
sudo systemctl daemon-reload
sudo systemctl enable --now kupy-eq.service

IP=$(hostname -I | awk '{print $1}')
echo ""
echo "Done! Open kupy eq at: http://${IP}:8080"
echo "Status: sudo systemctl status kupy-eq"
