@echo off
chcp 65001 >nul
setlocal EnableExtensions
cd /d "%~dp0"

rem 一键构建最新产物（绿色版为主）：
rem   build\libs\hdsl-web-<版本>.jar                          可 java -jar 直接跑
rem   build\jpackage\HDSL-web-<版本>-windows-<arch>-portable.zip  解压双击即用
rem
rem 用法：
rem   package.cmd           版本取最近的 git tag（去掉 v 前缀），没有则 0.1.0
rem   package.cmd 0.8.0     手动指定版本
rem
rem 前提检查（缺什么直接报错退出）：JDK 17+（jpackage/jlink 要完整 JDK）、Node.js 20+ 与 npm。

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
echo == 安装前端依赖（web\） ==
pushd web
call npm ci --no-audit --no-fund
if errorlevel 1 goto :fail
popd

echo.
echo == 构建 jar（assemble，跳过测试；SPA 由 Gradle 调 npm 构建） ==
call gradlew.bat --no-daemon assemble -x test -PreleaseVersion=%VERSION%
if errorlevel 1 goto :fail

echo.
echo == 生成绿色版 app-image ==
call gradlew.bat --no-daemon jpackageImage -PreleaseVersion=%VERSION%
if errorlevel 1 goto :fail

echo.
echo == 打包绿色版 exe（自解压）==
set "SEVEN=C:\Program Files\7-Zip\7z.exe"
set "SFX=C:\Program Files\7-Zip\7z.sfx"
if not exist "%SEVEN%" goto :fallback_zip
if not exist "%SFX%" goto :fallback_zip
set "PAYLOAD=build\jpackage\HDSL-payload-%ARCH%.7z"
set "CONFIG=build\jpackage\sfx-config-%ARCH%.txt"
set "EXE=build\jpackage\HDSL-web-%VERSION%-windows-%ARCH%.exe"
if exist "%PAYLOAD%" del /q "%PAYLOAD%"
"%SEVEN%" a -t7z -mx=9 "%PAYLOAD%" "build\jpackage\out\HDSL" >nul
if errorlevel 1 goto :fail
(
  echo ;!@Install@!UTF-8!
  echo Title="HDSL-web %VERSION% ^(%ARCH%^)"
  echo RunProgram="HDSL\HDSL.exe"
  echo InstallPath=%%%%S
  echo OverwriteMode="1"
  echo GUIMode="2"
  echo ;!@InstallEnd@!
) > "%CONFIG%"
if exist "%EXE%" del /q "%EXE%"
copy /b "%SFX%"+"%CONFIG%"+"%PAYLOAD%" "%EXE%" >nul
if errorlevel 1 goto :fail
for %%f in ("%EXE%") do echo     绿色版   %%~nxf  (%%~zf 字节)
goto :done

:fallback_zip
echo [警告] 没有找到 7-Zip 的 SFX 模块（%SFX%），退回落 portable.zip。
set "ZIP=build\jpackage\HDSL-web-%VERSION%-windows-%ARCH%-portable.zip"
if exist "%ZIP%" del /q "%ZIP%"
powershell -NoProfile -ExecutionPolicy Bypass -Command "Compress-Archive -Path 'build/jpackage/out/HDSL' -DestinationPath '%ZIP%' -Force"
if errorlevel 1 goto :fail
for %%f in ("%ZIP%") do echo     绿色版   %%~nxf  (%%~zf 字节)
goto :done

:done

echo.
echo == 完成 ==
dir /b build\libs\hdsl-web-*.jar 2>nul
for %%f in ("%ZIP%") do echo     绿色版   %%~nxf  (%%~zf 字节)
echo.
echo 绿色版用法：双击 HDSL-web-*-windows-*.exe，它会在旁边解出 HDSL\ 并启动面板。
echo 数据目录在 HDSL\data，删这个目录即卸载。
exit /b 0

:no_java
echo [错误] 找不到 java。请安装 JDK 17+（推荐 21，与 CI 一致）并把它放进 PATH。
exit /b 1
:old_java
echo [错误] JDK %JAVA_RAW% 太旧；构建需要 17+（推荐 21）。
exit /b 1
:no_jdk_tools
echo [错误] 缺少 jpackage/jlink。打包需要完整 JDK（不是 JRE）；推荐 Temurin/Zulu 的 JDK。
exit /b 1
:no_node
echo [错误] 找不到 node/npm。面板 SPA 构建需要 Node.js 20+（随装 npm）。
exit /b 1
:old_node
echo [错误] Node.js 版本太旧；构建面板 SPA 需要 20+。
exit /b 1
:fail
echo [错误] 构建失败，请查看上面的输出。
exit /b 1