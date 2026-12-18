@echo off
title Krane temporary relay
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\start-relay-tunnel.ps1"
echo.
pause
