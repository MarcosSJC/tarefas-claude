@echo off
cd /d "%~dp0"
if exist host.txt set /p ALLOWED_HOSTS=<host.txt
node server.js
