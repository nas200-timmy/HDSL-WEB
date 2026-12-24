@echo off
chcp 65001 >nul
setlocal EnableExtensions
cd /d "%~dp0"

rem 一键构建最新产物（绿色版为主）：
rem   build\libs\hdsl-web-<版本>.jar                          可 java -jar 直接跑
rem   build\jpackage\HDSL-web-<版本>-windows-<arch>.exe  单文件，双击运行（首次解压到旁边）
rem
rem 用法：
rem   package.cmd           版本取最近的 git tag（去掉 v 前缀），没有则 0.1.0
rem   package.cmd 0.8.0     手动指定版本
rem
rem 前提检查：JDK 17+（jpackage/jlink 要完整 JDK）、Node.js 20+ 与 npm；绿色版 exe 需要 Go（没有则退回落 zip）。

echo.
echo == 检查构建环境 ==

where java >nul 2>nul || goto :no_java
for /f "tokens=3" %%v in ('java -version 2^>^&1 ^| findstr /i "version"') do set "JAVA_RAW=%%~v"
if not defined JAVA_RAW goto :no_java
set "JAVA_MAJOR=%JAVA_RAW:"=%"
for /f "delims=." %%a in ("%JAVA_MAJOR%") do set "JAVA_MAJOR=%%a"
if "%JAVA_MAJOR%"=="1" set "JAVA_MAJOR=8"
if %JAVA_MAJOR% LSS 17 goto :old_java

where jpackage >nul 2>nul || goto :no_jdk_tools
where jlink >nul 2>nul || goto :no_jdk_tools

where node >nul 2>nul || goto :no_node
where npm >nul 2>nul || goto :no_node
for /f "tokens=1 delims=v." %%a in ('node -v') do set "NODE_MAJOR=%%a"
if %NODE_MAJOR% LSS 20 goto :old_node

echo     java     %JAVA_RAW%
echo     node     & node -v

rem ---------- 版本与平台 ----------
set "VERSION=%~1"
if not "%VERSION%"=="" goto :have_version
for /f "delims=" %%t in ('git describe --tags --abbrev=0 2^>nul') do set "TAG=%%t"
if defined TAG set "VERSION=%TAG:v=%"
:have_version
if "%VERSION%"=="" set "VERSION=0.1.0"

set "ARCH=%PROCESSOR_ARCHITECTURE%"
if /i "%ARCH%"=="AMD64" set "ARCH=amd64"
if /i "%ARCH%"=="ARM64" set "ARCH=arm64"

echo.
echo == 版本 %VERSION%（windows-%ARCH%） ==

rem ---------- 构建 ----------
echo.
echo == 安装前端与 Pi Agent Host 依赖（web\、brands\pi-web\） ==
pushd web
call npm ci --no-audit --no-fund
if errorlevel 1 goto :fail_popd
popd
pushd brands\pi-web
call npm ci --no-audit --no-fund
if errorlevel 1 goto :fail_popd
popd
pushd brands\pi-agegr
call npm ci --ignore-scripts --no-audit --no-fund
if errorlevel 1 goto :fail_popd
popd

echo.
echo == 构建 jar（assemble，跳过测试；SPA 与 Pi Host 由 Gradle 调 npm 构建） ==
call gradlew.bat --no-daemon assemble -x test -PreleaseVersion=%VERSION%
if errorlevel 1 goto :fail

echo.
echo == 生成绿色版 app-image ==
call gradlew.bat --no-daemon jpackageImage -PreleaseVersion=%VERSION%
if errorlevel 1 goto :fail

echo.
echo == 打包绿色版 exe（单文件启动器）==
set "EXE=build\jpackage\HDSL-web-%VERSION%-windows-%ARCH%.exe"
set "ZIP=build\jpackage\HDSL-web-%VERSION%-windows-%ARCH%-portable.zip"
where go >nul 2>nul
if errorlevel 1 goto :fallback_zip
set "LAUNCHER=packaging\portable-launcher"
set "PAYLOAD=%LAUNCHER%\payload.zip"
if exist "%PAYLOAD%" del /q "%PAYLOAD%"
powershell -NoProfile -ExecutionPolicy Bypass -Command "Compress-Archive -Path 'build/jpackage/out/HDSL' -DestinationPath '%PAYLOAD%' -Force"
if errorlevel 1 goto :fail
pushd "%LAUNCHER%"
set "GOOS=windows"
set "GOARCH=%ARCH%"
set "CGO_ENABLED=0"
go build -trimpath -ldflags "-s -w -X main.version=%VERSION% -X main.arch=%ARCH%" -o "%CD%\..\..\build\jpackage\HDSL-web-%VERSION%-windows-%ARCH%.exe" .
if errorlevel 1 (popd & goto :fail)
set "GOOS="
set "GOARCH="
set "CGO_ENABLED="
popd
for %%f in ("%EXE%") do echo     绿色版   %%~nxf  (%%~zf 字节)
goto :done

:fallback_zip
echo [警告] 没有找到 Go，退回落 portable.zip（发布用 CI/带 Go 的机器产出的单文件 exe）。
if exist "%ZIP%" del /q "%ZIP%"
powershell -NoProfile -ExecutionPolicy Bypass -Command "Compress-Archive -Path 'build/jpackage/out/HDSL' -DestinationPath '%ZIP%' -Force"
if errorlevel 1 goto :fail
for %%f in ("%ZIP%") do echo     绿色版   %%~nxf  (%%~zf 字节)

:done
echo.
echo == 完成 ==
dir /b build\libs\hdsl-web-*.jar 2>nul
if exist "%EXE%" for %%f in ("%EXE%") do echo     绿色版   %%~nxf  (%%~zf 字节)
if exist "%ZIP%" for %%f in ("%ZIP%") do echo     绿色版   %%~nxf  (%%~zf 字节)
echo.
echo 绿色版用法：双击 HDSL-web-*-windows-*.exe，首次运行在它旁边解出 HDSL\ 并启动；
echo 之后直接启动。数据目录 HDSL\data，删目录即卸载。
exit /b 0

:no_java
echo [错误] 找不到 java，请安装 JDK 17+ 并加入 PATH。 1>&2
exit /b 1
:old_java
echo [错误] 需要 JDK 17+，当前版本为 %JAVA_RAW%。 1>&2
exit /b 1
:no_jdk_tools
echo [错误] 找不到 jpackage 或 jlink，请使用完整 JDK（不是仅 JRE）。 1>&2
exit /b 1
:no_node
echo [错误] 找不到 node 或 npm，请安装 Node.js 20+。 1>&2
exit /b 1
:old_node
echo [错误] 需要 Node.js 20+。 1>&2
exit /b 1

:fail_popd
popd
:fail
echo.
echo [失败] 打包失败，请查看上方错误输出。 1>&2
exit /b 1
