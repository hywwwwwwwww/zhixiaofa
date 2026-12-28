@echo off
setlocal
title 职小法 - 一键启动
cd /d "%~dp0"
set "PORT=8080"
set "URL=http://localhost:%PORT%/zhixiaofa/"

echo.
echo ============================================
echo   职小法 · 一键启动
echo ============================================
echo.

REM ---------- 环境检查 ----------
where java >nul 2>nul
if errorlevel 1 goto nojava
where mvn >nul 2>nul
if errorlevel 1 goto nomvn

REM ---------- 8080 端口检查 ----------
netstat -ano | findstr ":%PORT% " | findstr "LISTENING" >nul
if errorlevel 1 goto port_free

REM 端口已被占用：先判断是不是职小法已经跑起来了
curl -s -m 3 "http://localhost:%PORT%/zhixiaofa/api/law-articles?pageSize=1" | findstr /C:"lawName" >nul 2>nul
if not errorlevel 1 goto already_running

echo [错误] 端口 %PORT% 已被其他程序占用，无法启动职小法。
echo        占用进程：
for /f "tokens=5" %%p in ('netstat -ano ^| findstr ":%PORT% " ^| findstr "LISTENING"') do (
    tasklist /FI "PID eq %%p" /NH
)
echo.
echo        请先关闭占用 %PORT% 端口的程序，或修改 pom.xml 里的端口后重试。
echo.
pause
exit /b 1

:already_running
echo [提示] 职小法已经在运行，直接打开浏览器。
start "" "%URL%"
ping -n 3 127.0.0.1 >nul
exit /b 0

:port_free
REM ---------- MySQL 提示（仅警告，不拦截） ----------
netstat -ano | findstr ":3306 " | findstr "LISTENING" >nul
if errorlevel 1 (
    echo [警告] 没有检测到本机 3306 端口在监听，MySQL 可能没有启动。
    echo        如果数据库不在本机，忽略此提示即可。
    echo.
)

REM ---------- 启动服务 ----------
REM 本地 .m2 已有 tomcat7 插件就离线启动（快）；否则联网下载依赖
set "MVN_OPTS=-o -B tomcat7:run"
if not exist "%USERPROFILE%\.m2\repository\org\apache\tomcat\maven\tomcat7-maven-plugin" (
    set "MVN_OPTS=-B tomcat7:run"
)

echo [1/2] 正在打开服务窗口并启动（Tomcat 7，首次约需 10 秒）...
start "职小法服务（关闭此窗口即停止）" /d "%~dp0" cmd /k mvn %MVN_OPTS%

echo [2/2] 等待服务就绪...
set /a TRY=0
:wait
set /a TRY+=1
curl -s -m 2 -f "http://localhost:%PORT%/zhixiaofa/" >nul 2>nul
if not errorlevel 1 goto ready
if %TRY% GEQ 60 goto timeout
ping -n 2 127.0.0.1 >nul
goto wait

:ready
echo.
echo 启动成功：%URL%
echo 管理员：admin / admin123    普通用户：zhangsan / 123456
start "" "%URL%"
ping -n 3 127.0.0.1 >nul
exit /b 0

:timeout
echo.
echo [错误] 等待 60 秒后服务仍未就绪，请查看「职小法服务」窗口里的日志。
echo        如果是首次运行（本地没有 Maven 依赖），请在服务窗口执行：
echo            mvn -B tomcat7:run
echo        不带 -o，需要联网下载依赖。
echo.
pause
exit /b 1

:nojava
echo [错误] 未找到 java，请确认已安装 JDK 17+ 并配置了 JAVA_HOME / PATH。
pause
exit /b 1

:nomvn
echo [错误] 未找到 mvn，请确认已安装 Maven 3.8+ 并配置了 PATH。
pause
exit /b 1
