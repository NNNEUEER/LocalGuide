@echo off
setlocal
pushd "%~dp0" || exit /b 1

set "NGINX_EXE=deploy\nginx\nginx.exe"
set "NGINX_PREFIX=%CD:\=/%/"

if not exist "%NGINX_EXE%" (
    echo Put nginx.exe in deploy\nginx\ before starting LocalGuide.
    goto failed
)

if not exist logs\ mkdir logs
if not exist temp\ mkdir temp

"%NGINX_EXE%" -p "%NGINX_PREFIX%" -c deploy/nginx.conf -t
if errorlevel 1 goto failed

start "LocalGuide Nginx" /min "%NGINX_EXE%" -p "%NGINX_PREFIX%" -c deploy/nginx.conf
if errorlevel 1 goto failed
popd
exit /b 0

:failed
popd
pause
exit /b 1
