@echo off
chcp 65001 >nul
setlocal
set ADB="C:\Program Files (x86)\ADB & Fastboot++\adb.exe"
set BOX=192.168.1.45:5555

echo == reconnect Phicomm N1 (%BOX%) ==
%ADB% start-server >nul 2>&1
%ADB% connect %BOX%
%ADB% devices -l

echo.
echo done. if the box rebooted or changed IP, edit BOX= in this file.
pause
