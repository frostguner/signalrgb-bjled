@echo off
title BJ_LED BLE Bridge for SignalRGB
cd /d "%~dp0"
python -c "import bleak" 2>nul || pip install -r requirements.txt
python bjled_bridge.py --hold
pause
